package com.example.feeder.feed

import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.LayoutInflater
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableIntStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.random.Random
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.UUID
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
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
import com.example.feeder.ai.CookService
import com.example.feeder.ai.EmbeddingService
import com.example.feeder.ai.SemanticMatcher
import com.example.feeder.discovery.DiscoveryDiagnosticsPolicy
import com.example.feeder.discovery.DiscoveryFilterPolicy
import com.example.feeder.discovery.DiscoveryFilterSettings
import com.example.feeder.discovery.DiscoveryLedger
import com.example.feeder.discovery.DiscoveryTelemetry
import com.example.feeder.discovery.DiscoveryWorker
import com.example.feeder.discovery.PoolQuotaPolicy
import com.example.feeder.discovery.PoolTargets
import com.example.feeder.menu.MenuScreen
import com.example.feeder.preference.CurationBreakdown
import com.example.feeder.preference.CurationContext
import com.example.feeder.preference.CurationPolicy
import com.example.feeder.preference.PreferenceEngine
import com.example.feeder.preference.SourceMixPolicy
import com.example.feeder.discovery.SourceWeightPolicy
import com.example.feeder.language.LanguageDetector
import com.example.feeder.language.LanguagePolicy
import com.example.feeder.repository.FeedRepository
import com.example.feeder.settings.CookReviewSheet
import com.example.feeder.saved.SavedBookmarkBadge
import com.example.feeder.saved.SavedVideosScreen
import com.example.feeder.settings.SettingsSheet
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.StoredSavedLink
import com.example.feeder.ui.components.FredLoadingMascot
import com.example.feeder.ui.components.FredLoadingOverlay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Streaming targets a stable 10-30 s forward buffer with a 1 s startup. */
private const val MIN_BUFFER_MS = 10_000
private const val MAX_BUFFER_MS = 30_000
private const val BUFFER_FOR_PLAYBACK_MS = 1_000
private const val BUFFER_AFTER_REBUFFER_MS = 2_000
private const val PLAYBACK_ERROR_TAG = "FeederPlayback"
private val HTTP_RESPONSE_CODE_PATTERN = Regex("""Response code:\s*(\d{3})""")

/** Two taps within this window (ms) count as a double-tap → eat. */
private const val DOUBLE_TAP_WINDOW_MS = 300L

/**
 * How many candidates resolve in parallel to fill the prefetch window.
 * Resolution can take 3-12 s per candidate (Invidious/yt-dlp/Reddit), so a
 * serial pipeline leaves the pager with a single page after a cold start.
 */
private const val RESOLVE_CONCURRENCY = 3

/**
 * Cap consecutive Instagram photo/login-wall resolution failures per Refeed so
 * a 90%-photo /p/ pool cannot burn dozens of yt-dlp attempts; a single reel
 * success resets the counter and a Refeed resets it too.
 */
private const val IG_MAX_CONSECUTIVE_FAILURES = 3

/** Minimum delay between WorkManager refill requests from the UI. */
private const val DISCOVERY_REQUEST_GATE_MS = 15_000L

/** Deferred-retry backoff after a resolve hard timeout (never quarantined). */
private const val DEFER_TIMEOUT_MS = 20_000L

private const val FEED_TAG = "FeederFeed"
private const val ZOOM_TAG = "FeederZoom"

private val ZoomStateSaver = listSaver<FullscreenZoomPolicy.ZoomState, Any>(
    save = {
        listOf(
            it.stage.name,
            it.fillProgress,
            it.extraScale,
            it.panX,
            it.panY,
        )
    },
    restore = { values ->
        val stage = runCatching {
            FullscreenZoomPolicy.ZoomStage.valueOf(values.getOrNull(0) as? String ?: "FIT")
        }.getOrDefault(FullscreenZoomPolicy.ZoomStage.FIT)
        fun floatAt(index: Int, fallback: Float): Float =
            (values.getOrNull(index) as? Float)?.takeIf { v -> v.isFinite() } ?: fallback
        FullscreenZoomPolicy.ZoomState(
            stage = stage,
            fillProgress = floatAt(1, 0f).coerceIn(0f, 1f),
            extraScale = floatAt(2, 1f).coerceIn(1f, FullscreenZoomPolicy.MAX_EXTRA_ZOOM),
            panX = floatAt(3, 0f),
            panY = floatAt(4, 0f),
        )
    },
)

private fun zoomFmt(value: Float): String =
    String.format(java.util.Locale.US, "%.3f", if (value.isFinite()) value else 0f)

/** Best-effort connectivity check so a transient outage never quarantines the whole pool. */
private fun isNetworkAvailable(context: Context): Boolean {
    return try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (_: Exception) {
        true
    }
}

private fun sourceFromName(name: String): Source =
    Source.values().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: Source.YOUTUBE

/** Overshooting ease-out used for the emoji "pop" (scale 0 → 1). */
private fun easeOutBack(t: Float): Float {
    val c1 = 1.70158f
    val c3 = c1 + 1f
    val u = t - 1f
    return 1f + c3 * u * u * u + c1 * u * u
}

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
            val delegate = CookieManager(null, CookiePolicy.ACCEPT_ALL)
            CookieHandler.setDefault(object : CookieHandler() {
                override fun get(
                    uri: java.net.URI,
                    requestHeaders: Map<String, List<String>>,
                ): Map<String, List<String>> =
                    if (RedirectCookiePolicy.shouldSendCookies(uri.host)) {
                        delegate.get(uri, requestHeaders)
                    } else {
                        emptyMap()
                    }

                override fun put(
                    uri: java.net.URI,
                    responseHeaders: Map<String, List<String>>,
                ) {
                    if (RedirectCookiePolicy.shouldStoreCookies(uri.host)) {
                        delegate.put(uri, responseHeaders)
                    }
                }
            })
        } catch (error: Throwable) {
            redirectCookieHandlerInitialized.set(false)
            Log.e(PLAYBACK_ERROR_TAG, "Unable to initialize redirect cookie handler", error)
        }
    }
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
    // Phase 3.2: automatic incremental cooking while the app is open.
    val cookService = remember { CookService.getInstance(context, storage, repository) }
    val cookStatus by cookService.state.collectAsState()
    var cookReviewOpen by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) cookService.onAppOpened()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // Phase 3.0b: shared ONNX embedding runtime (one session for feed + settings).
    val embeddingService = remember { EmbeddingService.getInstance(context, storage) }
    // Phase 3.0c: bounded, asynchronous candidate matcher over that runtime.
    val semanticMatcher = remember { SemanticMatcher(embeddingService) }

    // One-time: purge the Phase-2 placeholder interests and any cached
    // conversational/chatbot seeds left by the 0.6B query model.
    LaunchedEffect(Unit) {
        scope.launch(Dispatchers.IO) {
            repository.retireLegacyInterestSeeds()
            repository.sanitizeDiscoveryQueries()
        }
    }

    // Zero-error feed state:
    //  - feedItems contains ONLY candidates whose stream passed preflight
    //    resolution (so every visible pager page has a Ready stream).
    //  - resolvedStreams maps pageUrl -> validated stream.
    //  - failed candidates are quarantined in storage and never enter feedItems.
    var feedItems by remember { mutableStateOf<List<FeedItem>>(emptyList()) }
    // Slice 8: trailing skeleton pages reserved while in-flight candidates resolve.
    var placeholderCount by remember { mutableIntStateOf(0) }
    val resolvedStreams = remember { mutableStateMapOf<String, ResolvedStream>() }
    // C5: TikTok pages whose direct stream failed, shown through the official
    // embed player instead (pageUrl -> numeric post id). Playback only.
    val embedPages = remember { mutableStateMapOf<String, String>() }
    // Debug-only force switch so the embed path is testable on a real phone.
    val forceEmbed = remember { FeedDebug.forceTikTokEmbed(context) }
    val discoveryDiagnostics by DiscoveryTelemetry.state.collectAsState()
    var devOverlay by remember { mutableStateOf(FeedDebug.devOverlay(context)) }
    // C5: the embed tier is an endpoint too - a throttle (2005) backs it off
    // with the same exponential policy as every discovery endpoint instead of
    // being retried on every TikTok page.
    val embedBudget = remember { com.example.feeder.discovery.PlatformCooldowns(context) }
    fun embedBudgetEndpoint(): com.example.feeder.discovery.EndpointBudgetPolicy.Endpoint =
        embedBudget.standaloneEndpoint(
            "TIKTOK",
            "embed-player",
            com.example.feeder.discovery.EndpointBudgetPolicy.COOLDOWN_SEARCH,
        )
    fun embedAllowed(): Boolean {
        val endpoint = embedBudgetEndpoint()
        return !endpoint.disabled &&
            System.currentTimeMillis() - endpoint.lastUsedAt >= endpoint.cooldownMs
    }
    // Phase 2.9e: the breakdown that decided each page's position, kept for
    // the explainability panel (session-only, like resolvedStreams).
    val curationBreakdowns = remember { mutableStateMapOf<String, CurationBreakdown>() }
    val attemptedUrls = remember { mutableSetOf<String>() }
    // Async per-item resolve bookkeeping (head-of-line-free prefetch).
    val inFlightJobs = remember { java.util.concurrent.ConcurrentHashMap<String, Job>() }
    val inFlightEstimatedIndex = remember { java.util.concurrent.ConcurrentHashMap<String, Int>() }
    val inFlightStartedAt = remember { java.util.concurrent.ConcurrentHashMap<String, Long>() }
    val deferredTimeoutUntil = remember { java.util.concurrent.ConcurrentHashMap<String, Long>() }
    val igConsecutiveFailures = remember { AtomicInteger(0) }
    val rejectedUrls = remember { mutableSetOf<String>() }
    val eatenUrls = remember { mutableSetOf<String>() }
    // 3.2: user language filter (empty = all) + per-URL detection cache.
    var allowedLanguages by remember { mutableStateOf<List<String>>(emptyList()) }
    // User-controlled discovery filters (NSFW Reddit-only + AI all-platforms).
    var discoveryFilterSettings by remember { mutableStateOf(DiscoveryFilterSettings()) }
    var settingsTouchedFilters by remember { mutableStateOf(false) }
    // Top debug bar visibility (persisted setting, default OFF = clean feed).
    var debugMode by remember { mutableStateOf(false) }
    // Measured debug-bar height in px (includes status/cutout insets and grows
    // with font scale) so the unfolded InfoPanel clears it dynamically.
    var debugBarHeightPx by remember { mutableIntStateOf(0) }
    // 3.5f: platforms the user kept above 0% (all by default, one in strict mode).
    var activeSources by remember { mutableStateOf(SourceWeightPolicy.SOURCES.toSet()) }
    // Slice 8: full weights for weighted cross-source served-order mixing.
    var sourceWeights by remember { mutableStateOf(SourceWeightPolicy.BALANCED) }
    // Persistent weighted pick counts so resolver batches continue the source
    // rotation instead of restarting at the same prefix and starving IG/TikTok.
    val sourceScheduleCounts = remember { mutableMapOf<String, Int>() }
    val languageCache = remember { mutableMapOf<String, String>() }
    val playedIds = remember { mutableSetOf<Long>() }
    // The language IN the video: resolver metadata first (yt-dlp language,
    // FxTwitter lang, Arctic Shift language describe what is spoken, not where
    // it was uploaded), textual detection as the fallback.
    fun languageFor(item: FeedItem): String {
        if (item.videoLanguage.isNotBlank()) return item.videoLanguage
        return languageCache.getOrPut(item.pageUrl) {
            LanguageDetector.detect(
                listOfNotNull(item.title, item.creator, item.description).joinToString(" "),
            )
        }
    }
    var unplayedCount by remember { mutableIntStateOf(0) }
    var poolCountsBySource by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    val discoveryLedger by DiscoveryLedger.state.collectAsState()
    LaunchedEffect(discoveryLedger.generation, discoveryLedger.refeedPending) {
        igConsecutiveFailures.set(0)
    }
    var refeedRequested by remember { mutableStateOf(false) }
    var refeedGenerationBefore by remember { mutableStateOf(0L) }
    // Adopt a refeed that was already pending when the process restarted so
    // the update chip and page-ahead trimming stay consistent.
    LaunchedEffect(discoveryLedger.refeedPending) {
        if (discoveryLedger.refeedPending && !refeedRequested) {
            refeedRequested = true
            refeedGenerationBefore = discoveryLedger.generation
        }
    }
    val discoveryGate = remember { AtomicLong(0L) }
    // rememberSaveable: folding/unfolding or rotating keeps the menu open.
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    // Phase 2.7: storage settings, opened from the long-press action sheet.
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    // Persistent feed-level fullscreen boolean: survives page scrolls and is
    // only toggled off explicitly (bottom-right button / Back precedence).
    var fullscreenMode by rememberSaveable { mutableStateOf(false) }
    // Feed-level two-stage pinch zoom/pan state, independent of pageUrl and
    // persisted across scrolls (rememberSaveable via primitive fields). Reset
    // to FIT only when fullscreen exits (button / Back / ON_STOP).
    val zoomState = rememberSaveable(stateSaver = ZoomStateSaver) {
        mutableStateOf(FullscreenZoomPolicy.fit())
    }
    var viewportWidthPx by remember { mutableFloatStateOf(0f) }
    var viewportHeightPx by remember { mutableFloatStateOf(0f) }
    // Unfolded side menu open/collapsed state, stable across video scrolls.
    var infoPanelOpen by rememberSaveable { mutableStateOf(true) }
    val panelFraction = remember { Animatable(if (infoPanelOpen) 1f else 0f) }
    var sheetsWereOpen by remember { mutableStateOf(false) }
    var settingsWasOpen by remember { mutableStateOf(false) }
    var menuConfigDirty by remember { mutableStateOf(false) }
    // Long-press action sheet target + links already saved on device.
    var actionItem by remember { mutableStateOf<FeedItem?>(null) }
    var savedUrls by remember { mutableStateOf<Set<String>>(emptySet()) }
    var savedLinks by remember { mutableStateOf<List<StoredSavedLink>>(emptyList()) }
    var savedOpen by rememberSaveable { mutableStateOf(false) }
    val savedListState = rememberLazyListState()
    val density = LocalDensity.current
    val openMenuThresholdPx = with(density) { 72.dp.toPx() }

    // Phase 2.5c: preference engine, loaded lazily from the repository so the
    // UI never blocks waiting for it. Learns exclusively from explicit eat
    // signals — never watchtime or hidden engagement metrics.
    var preferenceEngine by remember {
        mutableStateOf<PreferenceEngine?>(null)
    }

    fun requestDiscoveryIfStale() {
        // A Refeed is already enqueued; never replace it with a background fill.
        if (refeedRequested) return
        // Offline: the resolver/pool loops wait and retry; never spawn extra
        // discovery or seed-generation work while there is no network.
        if (!isNetworkAvailable(context)) return
        val now = System.currentTimeMillis()
        val last = discoveryGate.get()
        if (now - last < DISCOVERY_REQUEST_GATE_MS) return
        if (!discoveryGate.compareAndSet(last, now)) return
        // When AI seeds are missing (fresh install / no batch yet), ask the
        // model for a batch if a text model is installed; FallbackQueryPolicy
        // still keeps discovery alive without one.
        scope.launch {
            if (repository.discoveryQueries().isEmpty()) {
                cookService.maybeRefreshDiscoveryQueries()
            }
        }
        // Do not wake WorkManager while every active platform is still cooling
        // down; the 4s pool loop will call again once a cooldown expires.
        if (!DiscoveryWorker.hasReadySource(context, activeSources)) return
        DiscoveryWorker.enqueue(context)
    }

    val pagerState = rememberPagerState(
        pageCount = { (feedItems.size + placeholderCount).coerceAtLeast(1) },
    )

    fun dropPagesAheadOfPager() {
        placeholderCount = 0
        val keep = (pagerState.currentPage + 1).coerceAtLeast(1)
        val keptUrls = if (feedItems.size > keep) {
            feedItems.take(keep).mapTo(HashSet()) { it.pageUrl }
        } else {
            feedItems.mapTo(HashSet()) { it.pageUrl }
        }
        if (feedItems.size > keep) {
            val dropped = feedItems.drop(keep)
            feedItems = feedItems.take(keep)
            dropped.forEach {
                resolvedStreams.remove(it.pageUrl)
                curationBreakdowns.remove(it.pageUrl)
                embedPages.remove(it.pageUrl)
                attemptedUrls.remove(it.pageUrl)
            }
        }
        // Cancel any in-flight resolutions that are no longer part of the
        // visible feed (Refeed/page drop): yt-dlp subprocesses get destroyed.
        for ((url, job) in inFlightJobs.toMap()) {
            if (url !in keptUrls) {
                job.cancel()
                inFlightJobs.remove(url)
                inFlightEstimatedIndex.remove(url)
                inFlightStartedAt.remove(url)
                StreamResolver.cancel(url)
            }
        }
        deferredTimeoutUntil.clear()
        sourceScheduleCounts.clear()
    }

    // Progressive Refeed: every healthy platform bumps the generation as soon
    // as its own unplayed share commits. Drop pages ahead immediately on each
    // bump; clear the update chip when the worker finishes this bounded run.
    LaunchedEffect(
        discoveryLedger.generation,
        discoveryLedger.refeedPending,
        refeedRequested,
    ) {
        if (RefeedUiPolicy.shouldDropPagesAhead(
                refeedRequested = refeedRequested,
                generationBefore = refeedGenerationBefore,
                currentGeneration = discoveryLedger.generation,
            )
        ) {
            val visibleBefore = feedItems.size
            dropPagesAheadOfPager()
            // Keep attemptedUrls only for items still visible on screen so
            // fresh Refeed candidates can be picked immediately.
            val visibleUrls = feedItems.mapTo(HashSet()) { it.pageUrl }
            attemptedUrls.retainAll(visibleUrls)
            refeedGenerationBefore = discoveryLedger.generation
            if (!RefeedUiPolicy.feedStaysVisibleAfterRefeed(visibleBefore, feedItems.size)) {
                Log.e("FeederFeed", "Refeed dropped the visible feed unexpectedly")
            }
            Log.i(
                "FeederFeed",
                "Refeed generation ${discoveryLedger.generation} committed progressively; " +
                    "kept ${feedItems.size} visible page(s), current=${pagerState.currentPage}",
            )
        }
        if (refeedRequested && !discoveryLedger.refeedPending) {
            refeedRequested = false
            Log.i(
                "FeederFeed",
                "Refeed update finished at generation ${discoveryLedger.generation}",
            )
        }
    }

    fun applyDiscoveryFiltersToUpcoming(settings: DiscoveryFilterSettings) {
        if (feedItems.isEmpty()) return
        val current = pagerState.currentPage.coerceIn(0, feedItems.lastIndex)
        val headSize = (current + 1).coerceAtMost(feedItems.size)
        val head = feedItems.take(headSize)
        val tail = feedItems.drop(headSize)
        if (tail.isEmpty()) return
        val keptTail = DiscoveryFilterPolicy.filterUpcoming(head, tail, settings)
        if (keptTail.size == tail.size) return
        val keptUrls = keptTail.mapTo(HashSet()) { it.pageUrl }
        val dropped = tail.filter { it.pageUrl !in keptUrls }
        for (item in dropped) {
            inFlightJobs.remove(item.pageUrl)?.cancel()
            StreamResolver.cancel(item.pageUrl)
            inFlightEstimatedIndex.remove(item.pageUrl)
            inFlightStartedAt.remove(item.pageUrl)
            deferredTimeoutUntil.remove(item.pageUrl)
            resolvedStreams.remove(item.pageUrl)
            curationBreakdowns.remove(item.pageUrl)
            embedPages.remove(item.pageUrl)
            attemptedUrls.remove(item.pageUrl)
        }
        feedItems = head + keptTail
        Log.d(
            "FeederFilter",
            "in-place queue refresh removed=${dropped.size} upcoming row(s); " +
                "keptHead=$headSize currentPage=$current " +
                "hideNsfw=${settings.hideRedditNsfw} hideAi=${settings.hideAiGenerated}",
        )
    }

    fun onDiscoveryFiltersChanged() {
        settingsTouchedFilters = true
        scope.launch {
            val settings = withContext(Dispatchers.IO) {
                repository.getDiscoveryFilterSettings()
            }
            discoveryFilterSettings = settings
            withContext(Dispatchers.IO) {
                repository.purgeFilteredUnplayed(settings)
            }
            applyDiscoveryFiltersToUpcoming(settings)
            unplayedCount = withContext(Dispatchers.IO) {
                repository.loadUnplayedCandidates().size
            }
            Log.d(
                "FeederFilter",
                "toggle applied in place hideNsfw=${settings.hideRedditNsfw} " +
                    "hideAi=${settings.hideAiGenerated} feedItems=${feedItems.size} " +
                    "unplayed=$unplayedCount",
            )
        }
    }

    suspend fun refreshFeedFilters(
        requireReadySource: Boolean = true,
        enqueueDiscovery: Boolean = true,
    ) {
        // Reload the preference engine & semantic interests so Menu/dial edits
        // immediately update curation scoring on the live feed.
        preferenceEngine = repository.getPreferenceEngine()
        semanticMatcher.setInterests(repository.semanticInterests())
        val languages = repository.languageFilter()
        val weights = repository.sourceWeights()
        val sources = SourceWeightPolicy.activeSources(weights)
        val filters = repository.getDiscoveryFilterSettings()
        allowedLanguages = languages
        activeSources = sources
        sourceWeights = weights
        discoveryFilterSettings = filters
        applyDiscoveryFiltersToUpcoming(filters)
        if (enqueueDiscovery && !refeedRequested &&
            (!requireReadySource || DiscoveryWorker.hasReadySource(context, sources))
        ) {
            DiscoveryWorker.enqueueImmediate(context)
        }
    }

    fun applyFeedConfigChange() {
        // Trim pre-resolved pages immediately; persistence has already landed
        // before this callback, so the filter reload + discovery enqueue can
        // follow without a save race.
        dropPagesAheadOfPager()
        scope.launch { refreshFeedFilters() }
    }

    fun startProgressiveRegeneration() {
        // Menu-change regeneration uses the same progressive per-platform
        // commit as the Refeed button: healthy platforms update immediately.
        refeedGenerationBefore = discoveryLedger.generation
        refeedRequested = true
        DiscoveryWorker.enqueueRefeed(context)
        dropPagesAheadOfPager()
        scope.launch { refreshFeedFilters(requireReadySource = false, enqueueDiscovery = false) }
        Log.i(
            "FeederFeed",
            "Progressive regeneration requested at generation $refeedGenerationBefore",
        )
    }

    // First-run seeding + initial discovery, then continuous background refill.
    LaunchedEffect(Unit) {
        discoveryFilterSettings = withContext(Dispatchers.IO) {
            repository.getDiscoveryFilterSettings()
        }
        debugMode = withContext(Dispatchers.IO) {
            repository.getAppSettings().debugMode
        }
        Log.d("FeederFeed", "Loaded debugMode=$debugMode")
        savedUrls = withContext(Dispatchers.IO) {
            // Phase 2.8: apply retention, fold journals and archive eats once
            // per start before the pool is read.
            repository.runStorageMaintenance()
            // Template seeds from early development are retired for good:
            // never seeded again, and any row still in the pool is hidden.
            repository.retireLegacyTestVideoSeeds()
            repository.savedPageUrls()
        }
        savedLinks = withContext(Dispatchers.IO) { repository.getSavedLinks() }
        savedUrls = savedLinks.map { it.pageUrl }.toSet()
        if (discoveryGate.compareAndSet(0L, System.currentTimeMillis())) {
            DiscoveryWorker.enqueue(context)
        }
        scope.launch { repository.refreshDiscoveryQuarantine() }
        // Load the preference engine (learned from eat events) once it exists.
        scope.launch {
            val engine = repository.getPreferenceEngine()
            preferenceEngine = engine
        }
        // Phase 3.0b/3.0c: keep feed_embeddings.json in step with eats + menu,
        // then rebuild the in-memory interest index from it. No-op when the
        // embedding model is not installed or nothing changed.
        scope.launch {
            embeddingService.backfill()
            semanticMatcher.setInterests(repository.semanticInterests())
        }
    }

    // Phase 3.0c + Slice 8: drains the bounded candidate queue only while the
    // prefetch window is open and the app is foregrounded. The curation loop
    // only reads the vector cache, so ONNX latency (or a missing model) can
    // never stall scrolling; a failed batch is re-queued with backoff.
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                val drainAllowed = PrefetchPolicy.shouldDrainSemantics(
                    feedSize = feedItems.size,
                    currentPage = pagerState.currentPage,
                    pending = semanticMatcher.pendingCount(),
                    foreground = true,
                )
                if (!drainAllowed) {
                    delay(500)
                    continue
                }
                val stored = semanticMatcher.runPending()
                delay(
                    when {
                        semanticMatcher.pendingCount() == 0 -> 500
                        stored == 0 -> 5_000
                        else -> 50
                    },
                )
            }
        }
    }

    // Menu/Settings edits happen behind the sheets. The Menu waits for its
    // persistence before invoking onConfigChanged, and on either sheet's close
    // we drop pre-resolved pages ahead of the pager, refresh the filters, and
    // enqueue a REPLACE discovery run when an active source is ready.
    LaunchedEffect(menuOpen, settingsOpen) {
        val open = menuOpen || settingsOpen
        if (open) {
            if (settingsOpen) {
                settingsWasOpen = true
                settingsTouchedFilters = false
            }
        }
        if (!open && sheetsWereOpen) {
            devOverlay = FeedDebug.devOverlay(context)
            when {
                refeedRequested -> {
                    // Refeed already persisted the menu/dials and enqueued the
                    // progressive generation update.
                    menuConfigDirty = false
                    Log.i("FeederFeed", "Menu closed after Refeed request; keeping progressive update")
                }
                menuConfigDirty -> {
                    menuConfigDirty = false
                    startProgressiveRegeneration()
                }
                settingsWasOpen -> {
                    if (settingsTouchedFilters) {
                        // Filters were already applied in place: keep the
                        // current player/position and upcoming pages intact.
                        settingsTouchedFilters = false
                        scope.launch {
                            refreshFeedFilters(
                                requireReadySource = false,
                                enqueueDiscovery = false,
                            )
                        }
                    } else {
                        applyFeedConfigChange()
                    }
                }
            }
            settingsWasOpen = false
        }
        sheetsWereOpen = open
    }

    // Resolver pipeline: silently pre-resolve candidates ahead of the current
    // page. Successes append to feedItems (randomized source-balanced order);
    // failures are quarantined and skipped WITHOUT ever touching the UI.
    // Lifecycle-bound: no network/probe loops run while backgrounded.
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        // Filters must be ready before the first pick, or the first pages
        // ignore strict source/language choices.
        allowedLanguages = repository.languageFilter()
        sourceWeights = repository.sourceWeights()
        activeSources = SourceWeightPolicy.activeSources(sourceWeights)
        coroutineScope {
        while (isActive) {
            val targetSize = PrefetchPolicy.targetSize(pagerState.currentPage)
            // Strict priority window: cancel stale jobs outside
            // [current - 1, current + 4] and kill their yt-dlp subprocess.
            for ((url, estPage) in inFlightEstimatedIndex.toMap()) {
                if (ResolverLanePolicy.shouldCancelStale(pagerState.currentPage, estPage)) {
                    inFlightJobs.remove(url)?.cancel()
                    inFlightEstimatedIndex.remove(url)
                    inFlightStartedAt.remove(url)
                    attemptedUrls.remove(url)
                    StreamResolver.cancel(url)
                    Log.i(
                        FEED_TAG,
                        "RESOLVE_STALE_CANCEL swipe=${pagerState.currentPage} estPage=$estPage url=$url",
                    )
                }
            }
            val effectiveWindow = feedItems.size + inFlightJobs.size
            if (feedItems.size >= targetSize) {
                placeholderCount = 0
                delay(250)
                continue
            }
            if (effectiveWindow >= targetSize) {
                delay(100)
                continue
            }
            if (!isNetworkAvailable(context)) {
                placeholderCount = 0
                delay(1_500)
                continue
            }
            val unplayedRaw = withContext(Dispatchers.IO) {
                repository.loadUnplayedCandidates()
            }
            val unplayed = DiscoveryFilterPolicy.filterQueue(
                unplayedRaw,
                discoveryFilterSettings,
            )
            unplayedCount = unplayed.size

            // Phase 2.9e: composite, explainable curation.
            //   1. Filter out already-attempted, rejected, and eaten URLs.
            //   2. Score every candidate: menu topic match + hidden-gem boost
            //      + format fit (formatMix) + one exploration draw, weighted by
            //      comfortMix. Explicit signals only - never watchtime.
            //   3. Order by that score while keeping source diversity and
            //      format pacing (no more than 3 short clips in a row).
            // The breakdown travels with the page so the InfoPanel can explain
            // exactly why it was served.
            val nowMs = System.currentTimeMillis()
            val remaining = unplayed.filter {
                val deferUntil = deferredTimeoutUntil[it.pageUrl]
                (deferUntil == null || nowMs >= deferUntil) &&
                    it.pageUrl !in attemptedUrls &&
                    !inFlightJobs.containsKey(it.pageUrl) &&
                    it.pageUrl !in rejectedUrls &&
                    it.pageUrl !in eatenUrls &&
                    it.source.uppercase() in activeSources &&
                    LanguagePolicy.allows(
                        languageFor(it),
                        allowedLanguages,
                    )
            }
            if (remaining.isEmpty()) {
                placeholderCount = 0
                // Always trigger discovery when no eligible candidates remain
                // for the active source/language filters, even if raw unplayed
                // count contains rows from disabled sources.
                requestDiscoveryIfStale()
                delay(800)
                continue
            }

            val engine = preferenceEngine
            val curationContext = CurationContext.of(engine?.userProfile).copy(
                // 3.0c: semantic TopicMatch when the profile index and a cached
                // candidate vector exist; otherwise the lexical score is kept.
                semanticIndex = semanticMatcher.interests,
                semanticVectors = semanticMatcher,
            )
            val rawCurated = CurationPolicy.curate(remaining, curationContext, Random)
            val igCapReached = igConsecutiveFailures.get() >= IG_MAX_CONSECUTIVE_FAILURES
            val curated = if (igCapReached && rawCurated.any {
                    it.item.source.equals("INSTAGRAM", ignoreCase = true)
                }
            ) {
                val deferredIg = rawCurated.filter {
                    it.item.source.equals("INSTAGRAM", ignoreCase = true)
                }
                for (scored in deferredIg) attemptedUrls.add(scored.item.pageUrl)
                Log.i(
                    FEED_TAG,
                    "Instagram churn cap ($IG_MAX_CONSECUTIVE_FAILURES consecutive " +
                        "photo/login-wall failures) reached; deferring ${deferredIg.size} " +
                        "IG candidate(s) to the next Refeed",
                )
                rawCurated.filterNot {
                    it.item.source.equals("INSTAGRAM", ignoreCase = true)
                }
            } else {
                rawCurated
            }
            // Slice 8: weighted cross-source served-order mixing (strict
            // 100% stays single-source; equal weights stay balanced). The
            // base split stays balanced, but the platform whose fetched
            // candidates match the menu best gets a bounded preference boost
            // so its videos are resolved/served first while fetching.
            val preferredWeights = SourceWeightPolicy.withMenuPreference(
                sourceWeights,
                discoveryLedger.sourceMenuMatch,
            )
            val mixed = SourceMixPolicy.mix(curated, preferredWeights) { it.item.source }

            // Rotate the first batch away from a same-source session tail so
            // the next appended page never extends a run to three.
            // Visible feedItems are never reordered.
            val lastSource = feedItems.lastOrNull()?.source
            val lastTwoSame = feedItems.size >= 2 &&
                feedItems[feedItems.size - 1].source == feedItems[feedItems.size - 2].source
            val preferred = if (lastTwoSame && lastSource != null) {
                val firstDifferent = mixed.indexOfFirst { it.item.source != lastSource }
                if (firstDifferent > 0) {
                    listOf(mixed[firstDifferent]) +
                        mixed.filterIndexed { index, _ -> index != firstDifferent }
                } else {
                    mixed
                }
            } else {
                mixed
            }
            // 3.0c: embed only the window that could be served next. The
            // matcher dedupes, caches per session and runs off this thread.
            preferred.take(PrefetchPolicy.SEMANTIC_WINDOW).forEach { semanticMatcher.enqueue(it.item) }
            val need = targetSize - feedItems.size - inFlightJobs.size
            // Carry the weighted source schedule across batches so every
            // platform (including Instagram and TikTok) gets its fair turn
            // instead of repeating the same 3-source prefix forever.
            val batch = SourceMixPolicy.pickBatch(
                items = curated,
                weights = preferredWeights,
                sourceOf = { it.item.source },
                scheduledCounts = sourceScheduleCounts,
                count = need.coerceIn(1, RESOLVE_CONCURRENCY),
            )
            batch.forEach { scored ->
                val source = scored.item.source.uppercase()
                sourceScheduleCounts[source] = (sourceScheduleCounts[source] ?: 0) + 1
            }
            if (batch.isEmpty()) {
                placeholderCount = 0
                if (unplayedCount < PoolTargets.LOW_WATER_MARK) requestDiscoveryIfStale()
                delay(800)
                continue
            }
            // Reserve trailing skeleton pages while the batch resolves, except
            // while a progressive Refeed update is pending.
            placeholderCount = if (RefeedUiPolicy.allowSkeletonPlaceholders(
                    feedItems.size,
                    refeedRequested,
                )
            ) {
                PrefetchPolicy.placeholderSlots(
                    feedSize = feedItems.size,
                    currentPage = pagerState.currentPage,
                    availableCandidates = remaining.size,
                )
            } else {
                0
            }

            // Resolve the batch CONCURRENTLY and append each candidate as soon
            // as its stream is ready. Serial resolution made cold start (and
            // the end of the prefetch window) feel frozen: a single slow
            // Invidious/Reddit candidate takes 3-12 s, so the pager held only
            // one page and swipes did nothing until it finished. Appending on
            // first success keeps the feed scrollable.
            batch.forEach { scored ->
                attemptedUrls.add(scored.item.pageUrl)
                curationBreakdowns[scored.item.pageUrl] = scored.breakdown
                Log.d(
                    FEED_TAG,
                    "pick ${scored.item.source}: topic=${scored.breakdown.matchPercent()} " +
                        "(lexical=${CurationPolicy.percent(scored.breakdown.lexicalMatch)} " +
                        "semantic=${CurationPolicy.percent(scored.breakdown.semanticMatch)}) " +
                        (scored.breakdown.semanticTopics.firstOrNull() ?: scored.breakdown.matchedTopics.firstOrNull() ?: "-"),
                )
            }
            val baseIndex = feedItems.size + inFlightJobs.size
            Log.d(
                FEED_TAG,
                "resolving ${batch.size} candidate(s) (window ${feedItems.size}/$targetSize, " +
                    "inFlight=${inFlightJobs.size}, pool ${remaining.size})",
            )
            batch.forEachIndexed { batchIndex, scored ->
                val candidate = scored.item
                val url = candidate.pageUrl
                attemptedUrls.add(url)
                curationBreakdowns[url] = scored.breakdown
                Log.d(
                    FEED_TAG,
                    "pick ${candidate.source}: topic=${scored.breakdown.matchPercent()} " +
                        "(lexical=${CurationPolicy.percent(scored.breakdown.lexicalMatch)} " +
                        "semantic=${CurationPolicy.percent(scored.breakdown.semanticMatch)}) " +
                        (scored.breakdown.semanticTopics.firstOrNull() ?: scored.breakdown.matchedTopics.firstOrNull() ?: "-"),
                )
                // Do NOT wait for the whole batch: each candidate resolves
                // independently and appends as soon as READY. A 25s YouTube
                // prefetch can never block TikTok/Reddit/X from appearing.
                val estimatedPage = baseIndex + batchIndex
                val priority = ResolverLanePolicy.priorityFor(
                    pagerState.currentPage,
                    estimatedPage,
                )
                val startedAt = android.os.SystemClock.elapsedRealtime()
                inFlightEstimatedIndex[url] = estimatedPage
                inFlightStartedAt[url] = startedAt
                Log.i(
                    FEED_TAG,
                    "RESOLVE_START swipeIndex=${pagerState.currentPage} estPage=$estimatedPage " +
                        "source=${candidate.source} priority=$priority " +
                        "lane=${ResolverLanePolicy.laneFor(url)} url=$url",
                )
                val job = launch(
                    Dispatchers.IO,
                    start = kotlinx.coroutines.CoroutineStart.LAZY,
                ) {
                    var timedOut = false
                    try {
                        var resolveError: String? = null
                        val stream: ResolvedStream? = try {
                            repository.resolveStreamFor(candidate, priority)
                        } catch (cancelled: CancellationException) {
                            val elapsedMs =
                                (android.os.SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
                            Log.i(
                                FEED_TAG,
                                "RESOLVE_CANCELLED swipeIndex=${pagerState.currentPage} " +
                                    "estPage=$estimatedPage source=${candidate.source} " +
                                    "elapsedMs=$elapsedMs url=$url",
                            )
                            throw cancelled
                        } catch (error: Exception) {
                            resolveError = error.message ?: "stream resolution failed"
                            timedOut = error is ResolveTimeoutException ||
                                resolveError.contains("Resolve timeout", ignoreCase = true)
                            val elapsedMs =
                                (android.os.SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
                            if (timedOut) {
                                // Never permanently quarantine on first timeout:
                                // defer this item behind ready ones and retry later.
                                withContext(Dispatchers.Main.immediate) {
                                    attemptedUrls.remove(url)
                                    deferredTimeoutUntil[url] =
                                        System.currentTimeMillis() + DEFER_TIMEOUT_MS
                                }
                                Log.w(
                                    FEED_TAG,
                                    "RESOLVE_DEFER_TIMEOUT swipeIndex=${pagerState.currentPage} " +
                                        "estPage=$estimatedPage source=${candidate.source} " +
                                        "priority=$priority elapsedMs=$elapsedMs error=$resolveError url=$url",
                                )
                            } else {
                                Log.w(
                                    FEED_TAG,
                                    "QUARANTINE source=${candidate.source} url=$url " +
                                        "reason=preflight:${error.message}",
                                )
                            }
                            null
                        }
                        if (stream == null) {
                            if (timedOut) return@launch
                            if (candidate.source.equals("INSTAGRAM", ignoreCase = true)) {
                                val reason = resolveError.orEmpty().lowercase()
                                if (reason.contains("instagram-photo-or-carousel") ||
                                    reason.contains("instagram-login-wall")
                                ) {
                                    igConsecutiveFailures.incrementAndGet()
                                }
                            }
                            // C5: a TikTok page neither TikWM nor the page
                            // parser could resolve still plays through the
                            // official embed player. Playback only - never a
                            // preference signal.
                            val embedPostId = if (isNetworkAvailable(context)) {
                                TikTokEmbedPolicy.postId(url)
                            } else {
                                null
                            }
                            if (embedPostId != null && embedAllowed()) {
                                withContext(Dispatchers.Main.immediate) {
                                    if (DiscoveryFilterPolicy.allows(candidate, discoveryFilterSettings)) {
                                        embedPages[url] = embedPostId
                                        if (feedItems.none { it.pageUrl == url }) {
                                            feedItems = feedItems + candidate
                                        }
                                    }
                                }
                                return@launch
                            }
                            if (isNetworkAvailable(context)) {
                                withContext(Dispatchers.Main.immediate) {
                                    rejectedUrls.add(url)
                                }
                                try {
                                    repository.rejectCandidate(
                                        candidate.id,
                                        candidate.source,
                                        resolveError ?: "stream resolution failed",
                                    )
                                    repository.refreshDiscoveryQuarantine()
                                } catch (error: Exception) {
                                    Log.w(FEED_TAG, "Could not quarantine $url", error)
                                }
                            } else {
                                // Transient outage: retry later instead of poisoning the pool.
                                withContext(Dispatchers.Main.immediate) {
                                    attemptedUrls.remove(url)
                                }
                            }
                            return@launch
                        }
                        if (allowedLanguages.isNotEmpty()) {
                            val isAudioLangSource = candidate.source.equals("YOUTUBE", ignoreCase = true) ||
                                candidate.source.equals("INSTAGRAM", ignoreCase = true)
                            val langDecision = LanguagePolicy.evaluate(
                                allowed = allowedLanguages,
                                audioLanguage = if (isAudioLangSource) stream.language else "",
                                platformLanguage = stream.language.ifBlank { candidate.videoLanguage },
                                regionCode = stream.region,
                                text = listOf(stream.title, stream.creator, stream.description)
                                    .filter { it.isNotBlank() }
                                    .joinToString(" "),
                            )
                            if (!langDecision.allowed) {
                                Log.i(
                                    FEED_TAG,
                                    "LANGUAGE_SKIP source=${candidate.source} url=$url " +
                                        "layer=${langDecision.layer} detected=${langDecision.effectiveLanguage} " +
                                        "allowed=$allowedLanguages region=${stream.region.ifBlank { "-" }}",
                                )
                                return@launch
                            }
                        }
                        if (candidate.source.equals("INSTAGRAM", ignoreCase = true)) {
                            igConsecutiveFailures.set(0)
                        }
                        withContext(Dispatchers.Main.immediate) {
                            deferredTimeoutUntil.remove(url)
                            val merged = VideoMetadata.merge(candidate, stream)
                            val tagged = if (merged.videoLanguage.isBlank() && stream.language.isNotBlank()) {
                                merged.copy(videoLanguage = stream.language)
                            } else {
                                merged
                            }
                            if (DiscoveryFilterPolicy.allows(tagged, discoveryFilterSettings)) {
                                resolvedStreams[url] = stream
                                if (feedItems.none { it.pageUrl == url }) {
                                    feedItems = feedItems + tagged
                                }
                            }
                            val totalMs =
                                (android.os.SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
                            Log.i(
                                FEED_TAG,
                                "RESOLVE_READY swipeIndex=${pagerState.currentPage} " +
                                    "estPage=$estimatedPage source=${candidate.source} " +
                                    "priority=$priority queueWaitMs=${stream.resolveQueueWaitMs} " +
                                    "execMs=${stream.resolveExecMs} pid=${stream.subprocessId.ifBlank { "-" }} " +
                                    "totalMs=$totalMs url=$url",
                            )
                        }
                    } finally {
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            inFlightJobs.remove(url)
                            inFlightEstimatedIndex.remove(url)
                            inFlightStartedAt.remove(url)
                        }
                    }
                }
                inFlightJobs[url] = job
                job.start()
            }
            // Recompute trailing skeleton slots from what is still unattempted.
            val stillAvailable = remaining.count { it.pageUrl !in attemptedUrls }
            placeholderCount = if (RefeedUiPolicy.allowSkeletonPlaceholders(
                    feedItems.size,
                    refeedRequested,
                )
            ) {
                PrefetchPolicy.placeholderSlots(
                    feedSize = feedItems.size,
                    currentPage = pagerState.currentPage,
                    availableCandidates = stillAvailable + batch.size,
                )
            } else {
                0
            }
            delay(20)
        }
        }
        }
    }

    // Rolling discovery refill + pool stats (4s cadence, never mutates order).
    // Lifecycle-bound so no pool reads/discovery requests run in background.
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var knownEatCount = -1
            while (isActive) {
                val unplayedRaw = withContext(Dispatchers.IO) {
                    repository.refreshDiscoveryQuarantine()
                    repository.loadUnplayedCandidates()
                }
                val unplayed = DiscoveryFilterPolicy.filterQueue(
                    unplayedRaw,
                    discoveryFilterSettings,
                )
                unplayedCount = unplayed.size
                val eligibleUnplayed = unplayed.filter {
                    it.source.uppercase() in activeSources &&
                        LanguagePolicy.allows(languageFor(it), allowedLanguages)
                }
                val sourceCounts = eligibleUnplayed
                    .groupingBy { it.source.uppercase() }
                    .eachCount()
                poolCountsBySource = sourceCounts
                val needsRefill = eligibleUnplayed.size < PoolTargets.LOW_WATER_MARK ||
                    PoolQuotaPolicy.needsRefill(sourceCounts, sourceWeights)
                if (needsRefill) requestDiscoveryIfStale()
                // A new eat adds a source-of-truth signal: refresh its vector and
                // the interest index in the background (never blocks the feed).
                val eatCount = withContext(Dispatchers.IO) { repository.getEatEvents().size }
                if (knownEatCount >= 0 && eatCount != knownEatCount) {
                    scope.launch {
                        embeddingService.backfill()
                        semanticMatcher.setInterests(repository.semanticInterests())
                    }
                }
                knownEatCount = eatCount
                delay(4_000)
            }
        }
    }

    val settledPage = pagerState.settledPage.coerceIn(
        0,
        (feedItems.size - 1).coerceAtLeast(0),
    )
    val settledItem = feedItems.getOrNull(settledPage)
    val settledStream = settledItem?.let { resolvedStreams[it.pageUrl] }
    // C5: the settled page's TikTok embed (a real fallback or the debug force).
    val settledEmbed = settledItem?.let { item ->
        embedPages[item.pageUrl] ?: if (forceEmbed && item.source == "TIKTOK") {
            TikTokEmbedPolicy.postId(item.pageUrl)
        } else {
            null
        }
    }

    fun embedFor(item: FeedItem): String? =
        embedPages[item.pageUrl] ?: if (forceEmbed && item.source == "TIKTOK") {
            TikTokEmbedPolicy.postId(item.pageUrl)
        } else {
            null
        }

    val fullscreenActive = fullscreenMode
    val settledCanFullscreen = settledItem != null &&
        FullscreenModePolicy.canEnter(
            hasStream = settledStream != null,
            hasEmbed = settledEmbed != null,
        )

    fun currentFillRatio(): Float = FullscreenZoomPolicy.fillRatio(
        viewportWidthPx,
        viewportHeightPx,
        feed.videoWidth.toFloat(),
        feed.videoHeight.toFloat(),
    )

    fun resetZoomToFit(reason: String) {
        val previous = zoomState.value
        zoomState.value = FullscreenZoomPolicy.exit()
        feed.resetPlayerTransform()
        Log.i(
            ZOOM_TAG,
            "reset reason=$reason fromStage=${previous.stage} " +
                "fromFillProgress=${zoomFmt(previous.fillProgress)} " +
                "fromExtraScale=${zoomFmt(previous.extraScale)} " +
                "fromPan=${zoomFmt(previous.panX)},${zoomFmt(previous.panY)} " +
                "-> stage=FIT fillProgress=0.000 extraScale=1.000 totalScale=1.000 pan=0.000,0.000",
        )
    }

    fun applyPinchZoom(zoomChange: Float, panX: Float, panY: Float) {
        val current = zoomState.value
        val next = FullscreenZoomPolicy.applyPinch(
            state = current,
            zoomChange = zoomChange,
            panDeltaX = panX,
            panDeltaY = panY,
            viewportW = viewportWidthPx,
            viewportH = viewportHeightPx,
            videoW = feed.videoWidth.toFloat(),
            videoH = feed.videoHeight.toFloat(),
        )
        if (next == current) return
        zoomState.value = next
        val fill = currentFillRatio()
        val total = FullscreenZoomPolicy.effectiveScale(next, fill)
        Log.d(
            ZOOM_TAG,
            "pinch update stage=${next.stage} fillProgress=${zoomFmt(next.fillProgress)} " +
                "fillRatio=${zoomFmt(fill)} extraScale=${zoomFmt(next.extraScale)} " +
                "totalScale=${zoomFmt(total)} panX=${zoomFmt(next.panX)} panY=${zoomFmt(next.panY)} " +
                "viewport=${viewportWidthPx.toInt()}x${viewportHeightPx.toInt()} " +
                "videoSize=${feed.videoWidth}x${feed.videoHeight} " +
                "zoomChange=${zoomFmt(zoomChange)} panDelta=${zoomFmt(panX)},${zoomFmt(panY)}",
        )
        if (next.stage != current.stage) {
            Log.i(
                ZOOM_TAG,
                "stage transition ${current.stage}->${next.stage} " +
                    "fillProgress=${zoomFmt(next.fillProgress)} fillRatio=${zoomFmt(fill)} " +
                    "extraScale=${zoomFmt(next.extraScale)} totalScale=${zoomFmt(total)} " +
                    "panX=${zoomFmt(next.panX)} panY=${zoomFmt(next.panY)} " +
                    "viewport=${viewportWidthPx.toInt()}x${viewportHeightPx.toInt()} " +
                    "videoSize=${feed.videoWidth}x${feed.videoHeight}",
            )
        }
    }

    val onPinchStart: () -> Unit = {
        val current = zoomState.value
        val fill = currentFillRatio()
        Log.i(
            ZOOM_TAG,
            "pinch start stage=${current.stage} fillProgress=${zoomFmt(current.fillProgress)} " +
                "fillRatio=${zoomFmt(fill)} extraScale=${zoomFmt(current.extraScale)} " +
                "totalScale=${zoomFmt(FullscreenZoomPolicy.effectiveScale(current, fill))} " +
                "panX=${zoomFmt(current.panX)} panY=${zoomFmt(current.panY)} " +
                "viewport=${viewportWidthPx.toInt()}x${viewportHeightPx.toInt()} " +
                "videoSize=${feed.videoWidth}x${feed.videoHeight}",
        )
    }
    val onPinchEnd: () -> Unit = {
        val current = zoomState.value
        val fill = currentFillRatio()
        Log.i(
            ZOOM_TAG,
            "pinch end stage=${current.stage} fillProgress=${zoomFmt(current.fillProgress)} " +
                "fillRatio=${zoomFmt(fill)} extraScale=${zoomFmt(current.extraScale)} " +
                "totalScale=${zoomFmt(FullscreenZoomPolicy.effectiveScale(current, fill))} " +
                "panX=${zoomFmt(current.panX)} panY=${zoomFmt(current.panY)} " +
                "viewport=${viewportWidthPx.toInt()}x${viewportHeightPx.toInt()} " +
                "videoSize=${feed.videoWidth}x${feed.videoHeight}",
        )
    }

    // Toggle is feed-level: entering uses the current playable direct stream,
    // exiting is always allowed even after scrolling onto any page.
    fun toggleFullscreen(item: FeedItem? = settledItem) {
        if (fullscreenActive) {
            fullscreenMode = false
            resetZoomToFit("explicit_exit")
            Log.i(FEED_TAG, "Fullscreen exited explicitly")
            return
        }
        val target = item ?: return
        val canEnter = FullscreenModePolicy.canEnter(
            hasStream = resolvedStreams[target.pageUrl] != null,
            hasEmbed = embedFor(target) != null,
        )
        if (canEnter) {
            resetZoomToFit("enter_fullscreen")
            fullscreenMode = true
            Log.i(FEED_TAG, "Fullscreen entered page=${target.pageUrl}")
        }
    }

    FullscreenSystemBars(enabled = fullscreenActive)

    // Saved Videos is a separate page: the feed's player pauses and its
    // surface is hidden while it is open, then resumes exactly where it was.
    // The feed PagerState/index/pool are never mutated by this page.
    var savedPausedFeedWasPlaying by remember { mutableStateOf(false) }
    LaunchedEffect(savedOpen) {
        if (savedOpen) {
            savedPausedFeedWasPlaying = feed.player.playWhenReady
            feed.player.pause()
            feed.setSurfaceVisible(false)
        } else {
            feed.setSurfaceVisible(settledEmbed == null)
            if (savedPausedFeedWasPlaying) feed.player.play()
            savedPausedFeedWasPlaying = false
        }
    }

    // Page scroll preserves the feed-level zoom stage/extraScale and only
    // re-centers pan for the new clip (which computes its own fillRatio).
    LaunchedEffect(settledPage, fullscreenActive) {
        if (!fullscreenActive) return@LaunchedEffect
        val before = zoomState.value
        val after = FullscreenZoomPolicy.onPageChanged(before)
        zoomState.value = after
        val fill = currentFillRatio()
        Log.i(
            ZOOM_TAG,
            "page=$settledPage preserved stage=${after.stage} " +
                "fillProgress=${zoomFmt(after.fillProgress)} extraScale=${zoomFmt(after.extraScale)} " +
                "fillRatio=${zoomFmt(fill)} " +
                "totalScale=${zoomFmt(FullscreenZoomPolicy.effectiveScale(after, fill))} " +
                "panX=${zoomFmt(after.panX)} panY=${zoomFmt(after.panY)} " +
                "viewport=${viewportWidthPx.toInt()}x${viewportHeightPx.toInt()} " +
                "videoSize=${feed.videoWidth}x${feed.videoHeight}",
        )
    }

    // Fold/unfold/rotation or a newly reported video size keeps stage and
    // extraScale while recomputing against the new metrics and clamping pan.
    LaunchedEffect(
        fullscreenActive,
        viewportWidthPx,
        viewportHeightPx,
        feed.videoWidth,
        feed.videoHeight,
    ) {
        if (!fullscreenActive) return@LaunchedEffect
        if (viewportWidthPx <= 0f || viewportHeightPx <= 0f) return@LaunchedEffect
        val before = zoomState.value
        val reconciled = FullscreenZoomPolicy.reconcile(
            before,
            viewportWidthPx,
            viewportHeightPx,
            feed.videoWidth.toFloat(),
            feed.videoHeight.toFloat(),
        )
        if (reconciled != before) zoomState.value = reconciled
        val fill = currentFillRatio()
        Log.i(
            ZOOM_TAG,
            "metrics viewport=${viewportWidthPx.toInt()}x${viewportHeightPx.toInt()} " +
                "video=${feed.videoWidth}x${feed.videoHeight} fillRatio=${zoomFmt(fill)} " +
                "stage=${reconciled.stage} fillProgress=${zoomFmt(reconciled.fillProgress)} " +
                "extraScale=${zoomFmt(reconciled.extraScale)} " +
                "totalScale=${zoomFmt(FullscreenZoomPolicy.effectiveScale(reconciled, fill))} " +
                "panX=${zoomFmt(reconciled.panX)} panY=${zoomFmt(reconciled.panY)}",
        )
    }

    // Feed the settled page's already-validated stream into the shared player.
    LaunchedEffect(settledPage, settledItem?.id, settledStream?.streamUrl, settledEmbed) {
        if (savedOpen) return@LaunchedEffect
        // A SurfaceView draws over other views: hide it on embed pages.
        feed.setSurfaceVisible(settledEmbed == null)
        if (settledItem != null && settledStream != null && settledEmbed == null) {
            Log.i(
                PLAYBACK_ERROR_TAG,
                "LOAD source=${settledItem.source} page=${settledPage} " +
                    "url=${settledItem.pageUrl} title=\"${settledItem.title.take(90)}\"",
            )
            feed.play(settledPage, settledStream)
        } else {
            feed.stopAndClear()
        }
        if (settledItem != null && (settledStream != null || settledEmbed != null)) {
            if (playedIds.add(settledItem.id)) {
                withContext(Dispatchers.IO) {
                    try {
                        repository.markPlayed(settledItem.id)
                    } catch (error: Exception) {
                        Log.w(FEED_TAG, "Could not mark played ${settledItem.pageUrl}", error)
                    }
                }
            }
        }
    }

    // Silently quarantines one page and advances to the next (runtime playback
    // error or an embed that never became ready). Never shows an error.
    suspend fun removePage(item: FeedItem, reason: String = "runtime playback error") {
        Log.w(
            FEED_TAG,
            "QUARANTINE source=${item.source} url=${item.pageUrl} reason=runtime:$reason",
        )
        rejectedUrls.add(item.pageUrl)
        resolvedStreams.remove(item.pageUrl)
        embedPages.remove(item.pageUrl)
        curationBreakdowns.remove(item.pageUrl)
        // Update the visible list synchronously BEFORE any suspension. The
        // runtime-error effect calls feed.stopAndClear() first, which clears
        // playbackError and triggers recomposition/cancellation of that effect.
        // Doing the feedItems removal after a suspending IO block left the
        // rejected page in feedItems with no resolved stream -> a permanent
        // black spinner + URL at the bottom.
        val removal = FeedFailurePolicy.planRemoval(feedItems) { it.pageUrl == item.pageUrl }
        if (removal != null) {
            feedItems = removal.remaining
        }
        val target = removal?.targetPage ?: -1
        // Quarantine persistence must survive the effect cancellation above.
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                repository.rejectCandidate(item.id, item.source, reason)
                repository.refreshDiscoveryQuarantine()
            } catch (error: Exception) {
                Log.w(FEED_TAG, "Could not quarantine ${item.pageUrl}", error)
            }
        }
        if (target >= 0) {
            try {
                pagerState.scrollToPage(target)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Pager may be leaving composition; next frame clamps itself.
            }
        }
    }

    // A player that stays in BUFFERING with no error (hung CDN/connection)
    // must not leave a black loading screen forever; after the bounded stall
    // timeout treat it as a runtime playback error so the normal skip path
    // advances to the next validated video.
    LaunchedEffect(feed.isBuffering, settledPage, settledStream?.streamUrl, lifecycleOwner) {
        if (!feed.isBuffering || feed.playbackError != null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            while (isActive && feed.isBuffering && feed.playbackError == null) {
                if (PlaybackStallPolicy.isStalled(
                        startedAtMs = startedAt,
                        nowMs = android.os.SystemClock.elapsedRealtime(),
                    )
                ) {
                    Log.w(FEED_TAG, "Playback stalled while buffering; skipping ${settledItem?.pageUrl}")
                    feed.reportStallTimeout()
                    break
                }
                delay(500)
            }
        }
    }

    // Runtime playback failure (e.g. CDN URL expired between preflight and
    // play): quarantine + silently remove the item and continue on the next
    // validated video. No error text is ever shown to the user.
    LaunchedEffect(feed.playbackError, settledPage, settledItem?.pageUrl, lifecycleOwner) {
        val error = feed.playbackError ?: return@LaunchedEffect
        val item = settledItem ?: return@LaunchedEffect
        val stream = settledStream ?: return@LaunchedEffect
        if (!isNetworkAvailable(context)) {
            // Connectivity dropped mid-stream: wait and retry the same item
            // instead of quarantining a perfectly valid candidate. Wait only
            // while the app is in the foreground.
            Log.w(FEED_TAG, "Offline during playback; will retry ${item.pageUrl}")
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive && !isNetworkAvailable(context)) delay(1_000)
            }
            if (isActive) feed.replay(settledPage, stream)
            return@LaunchedEffect
        }
        Log.w(FEED_TAG, "Runtime playback error; skipping ${item.pageUrl}: $error")
        feed.stopAndClear()
        // removePage also writes the structured QUARANTINE line.
        removePage(item, error)
    }

    // Phase 2.7.1: bound session memory. Pages far behind the settled one are
    // compacted (heavy strings dropped, stream released) while list indices and
    // pager keys stay stable, so scrolling never jumps.
    var prunedThrough by remember { mutableIntStateOf(0) }
    LaunchedEffect(settledPage) {
        val plan = FeedMemoryPolicy.plan(feedItems, settledPage, prunedThrough)
        if (plan.prunedUrls.isEmpty() && plan.prunedThrough == prunedThrough) return@LaunchedEffect
        plan.prunedUrls.forEach {
            resolvedStreams.remove(it)
            curationBreakdowns.remove(it)
        }
        if (plan.items !== feedItems) feedItems = plan.items
        prunedThrough = plan.prunedThrough
    }

    // Scrolling back into a compacted page resolves it again on demand.
    // A failed re-resolve must not leave the page stuck as a black spinner:
    // wait while offline, otherwise remove/quarantine the dead page.
    LaunchedEffect(settledPage, settledItem?.id) {
        val item = settledItem ?: return@LaunchedEffect
        if (!FeedMemoryPolicy.isCompacted(item)) return@LaunchedEffect
        if (resolvedStreams.containsKey(item.pageUrl)) return@LaunchedEffect
        while (isActive && !resolvedStreams.containsKey(item.pageUrl)) {
            if (!isNetworkAvailable(context)) {
                delay(1_500)
                continue
            }
            var failure: String? = null
            val stream = withContext(Dispatchers.IO) {
                try {
                    repository.resolveStreamFor(item)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failure = error.message ?: "stream resolution failed"
                    Log.w(FEED_TAG, "Could not re-resolve pruned page ${item.pageUrl}", error)
                    null
                }
            }
            if (stream != null) {
                resolvedStreams[item.pageUrl] = stream
                break
            }
            if (!isNetworkAvailable(context)) continue
            Log.w(
                FEED_TAG,
                "Re-resolve failed for pruned page ${item.pageUrl}; removing it: $failure",
            )
            removePage(item, failure ?: "stream resolution failed")
            break
        }
    }

    // WindowWidthSizeClass.Medium starts at 600dp: wide windows use the
    // 60/40 split with a collapsible side InfoPanel; compact windows keep the
    // full-screen player overlay. Fullscreen mode keeps the pager live and
    // scrollable across both layouts.
    val useSplitLayout = windowSizeClass.widthSizeClass != WindowWidthSizeClass.Compact
    val sheetOpen = actionItem != null || cookReviewOpen
    val overlayOpen = menuOpen || settingsOpen || savedOpen
    // Leaving the app (background/foreground switch) ends fullscreen instead
    // of surprising the user on return; explicit Back/overlay precedence is
    // handled below.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && fullscreenMode) {
                fullscreenMode = false
                resetZoomToFit("on_stop")
                Log.i(FEED_TAG, "Fullscreen cleared on leaving foreground")
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    BackHandler(
        enabled = FullscreenModePolicy.backTarget(
            sheetOpen = sheetOpen,
            overlayOpen = overlayOpen,
            fullscreenActive = fullscreenActive,
        ) == FullscreenModePolicy.BackTarget.EXIT_FULLSCREEN,
    ) {
        fullscreenMode = false
        resetZoomToFit("back")
        Log.i(FEED_TAG, "Fullscreen exited via Back")
    }

    // Applies the feed-level zoom/pan to the shared TextureView-backed
    // PlayerView every time it changes, without recomposing the whole feed.
    ApplyPlayerZoom(
        feed = feed,
        zoomState = zoomState,
        fullscreenActive = fullscreenActive,
        viewportW = viewportWidthPx,
        viewportH = viewportHeightPx,
    )

    var rootWidthPx by remember { mutableIntStateOf(0) }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .clipToBounds()
            .onSizeChanged {
                rootWidthPx = it.width
                viewportWidthPx = it.width.toFloat()
                viewportHeightPx = it.height.toFloat()
            }
            // Swipe right-to-left anywhere on the feed to slide the Menu in.
            // Vertical drags are left to the VerticalPager and horizontal
            // drags on the scrub bar are consumed by its Slider first. The
            // collapsed right-edge pull notch owns its own drag region.
            .pointerInput(menuOpen, fullscreenActive, useSplitLayout, openMenuThresholdPx) {
                if (menuOpen || fullscreenActive) return@pointerInput
                val notchExclusionPx = with(density) { 44.dp.toPx() }
                var totalDragX = 0f
                var ignore = false
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        ignore = useSplitLayout && rootWidthPx > 0 &&
                            offset.x >= rootWidthPx - notchExclusionPx
                        totalDragX = 0f
                    },
                    onHorizontalDrag = { _, dragAmount ->
                        if (!ignore) totalDragX += dragAmount
                    },
                    onDragEnd = {
                        if (!ignore && totalDragX <= -openMenuThresholdPx) {
                            menuOpen = true
                        }
                        totalDragX = 0f
                        ignore = false
                    },
                    onDragCancel = {
                        totalDragX = 0f
                        ignore = false
                    },
                )
            },
    ) {
        val rootWidthPxFloat = constraints.maxWidth.toFloat().takeIf { it > 0f }
            ?: rootWidthPx.toFloat()
        val panelWidthPx = rootWidthPxFloat * InfoPanelMotionPolicy.PANEL_WIDTH_FRACTION
        val currentPanelFraction = panelFraction.value
        val videoWidthPx = rootWidthPxFloat *
            InfoPanelMotionPolicy.videoWidthFraction(currentPanelFraction)
        val videoWidthDp = with(density) { videoWidthPx.toDp() }
        val panelWidthDp = with(density) { panelWidthPx.toDp() }
        val panelDragState = rememberDraggableState { delta ->
            val next = InfoPanelMotionPolicy.fractionForDrag(
                startFraction = panelFraction.value,
                dragX = delta,
                panelWidthPx = panelWidthPx,
            )
            scope.launch { panelFraction.snapTo(next) }
        }
        fun settlePanel(dragVelocityPxPerSec: Float) {
            val open = InfoPanelMotionPolicy.shouldStayOpen(
                fraction = panelFraction.value,
                dragVelocityPxPerSec = dragVelocityPxPerSec,
                panelWidthPx = panelWidthPx,
            )
            infoPanelOpen = open
            scope.launch {
                panelFraction.animateTo(if (open) 1f else 0f, animationSpec = tween(240))
            }
        }
        fun openPanel() {
            infoPanelOpen = true
            scope.launch {
                panelFraction.animateTo(1f, animationSpec = tween(240))
            }
        }

        // One player surface for the whole feed, fixed behind the pager (or
        // filling the window in fullscreen). Pages only draw overlays, so
        // scrolling never re-creates the video surface.
        val surfaceModifier = when {
            fullscreenActive -> Modifier
                .fillMaxSize()
                .clipToBounds()
            useSplitLayout -> Modifier
                .fillMaxHeight()
                .width(videoWidthDp)
                .align(Alignment.CenterStart)
                .clipToBounds()
            else -> Modifier
                .fillMaxSize()
                .clipToBounds()
        }
        PlayerSurface(feed = feed, modifier = surfaceModifier)

        val initialLoading = RefeedUiPolicy.shouldShowInitialLoading(
            feedItems.size,
            refeedRequested && discoveryLedger.refeedPending,
        )
        if (initialLoading && !fullscreenActive) {
            // Loading-only initial cold-start state: never an error screen and
            // never shown by Refeed while a video is already playing.
            FredLoadingOverlay(
                modifier = Modifier.fillMaxSize(),
                mascotSize = 88.dp,
                label = "Finding available videos…",
            )
        } else if (!useSplitLayout || fullscreenActive) {
            val showOverlay = !fullscreenActive
            FeedPager(
                feed = feed,
                pagerState = pagerState,
                items = feedItems,
                placeholderCount = placeholderCount,
                resolvedStreams = resolvedStreams,
                embedPostIds = embedPages,
                forceEmbed = forceEmbed,
                repository = repository,
                showOverlay = showOverlay,
                fullscreenActive = fullscreenActive,
                debugMode = debugMode,
                eatenUrls = eatenUrls,
                onLongPress = { actionItem = it },
                onEaten = { cookService.onEatRecorded() },
                onFullscreen = { item -> toggleFullscreen(item) },
                onEmbedOutcome = { success, transient ->
                    embedBudget.recordStandalone(embedBudgetEndpoint(), success, transient)
                    FeedDebug.recordEmbedOutcome(
                        context,
                        when {
                            success -> "ready"
                            transient -> "throttled"
                            else -> "failed"
                        },
                    )
                },
                onEmbedFailed = { failed ->
                    scope.launch { removePage(failed, "embed player failed") }
                },
                onPinchStart = onPinchStart,
                onPinchEnd = onPinchEnd,
                onPinch = { zoomChange, panX, panY ->
                    applyPinchZoom(zoomChange, panX, panY)
                },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            FeedPager(
                feed = feed,
                pagerState = pagerState,
                items = feedItems,
                placeholderCount = placeholderCount,
                resolvedStreams = resolvedStreams,
                embedPostIds = embedPages,
                forceEmbed = forceEmbed,
                repository = repository,
                showOverlay = false,
                fullscreenActive = false,
                debugMode = debugMode,
                eatenUrls = eatenUrls,
                onLongPress = { actionItem = it },
                onEaten = { cookService.onEatRecorded() },
                onFullscreen = { item -> toggleFullscreen(item) },
                onEmbedOutcome = { success, transient ->
                    embedBudget.recordStandalone(embedBudgetEndpoint(), success, transient)
                    FeedDebug.recordEmbedOutcome(
                        context,
                        when {
                            success -> "ready"
                            transient -> "throttled"
                            else -> "failed"
                        },
                    )
                },
                onEmbedFailed = { failed ->
                    scope.launch { removePage(failed, "embed player failed") }
                },
                onPinchStart = onPinchStart,
                onPinchEnd = onPinchEnd,
                onPinch = { zoomChange, panX, panY ->
                    applyPinchZoom(zoomChange, panX, panY)
                },
                modifier = Modifier
                    .fillMaxHeight()
                    .width(videoWidthDp)
                    .align(Alignment.CenterStart),
            )
            if (currentPanelFraction > 0.001f) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(panelWidthDp)
                        .offset { IntOffset(videoWidthPx.roundToInt(), 0) },
                ) {
                    InfoPanel(
                        feed = feed,
                        pagerState = pagerState,
                        items = feedItems,
                        resolvedStreams = resolvedStreams,
                        breakdowns = curationBreakdowns,
                        debugBarVisible = debugMode && FeedDebug.isDebuggable(context),
                        debugBarHeightDp = with(density) {
                            debugBarHeightPx.toDp().value
                        },
                        onAction = { actionItem = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                    // Hide gesture: drag left-to-right strictly from the left
                    // edge strip of the side panel (never collides with the
                    // global right-to-left menu gesture).
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .fillMaxHeight()
                            .width(InfoPanelMotionPolicy.EDGE_DRAG_WIDTH_DP.dp)
                            .draggable(
                                state = panelDragState,
                                orientation = Orientation.Horizontal,
                                onDragStopped = { velocity -> settlePanel(velocity) },
                            ),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(start = 3.dp)
                                .width(4.dp)
                                .height(44.dp)
                                .background(
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                                    RoundedCornerShape(2.dp),
                                ),
                        )
                    }
                }
            }
        }

        // Fullscreen contract: the ONLY visible chrome is this single 48dp
        // bottom-right Exit fullscreen toggle (clear of cutouts/nav insets).
        if (fullscreenActive) {
            FullscreenCornerButton(
                isFullscreen = true,
                enabled = true,
                onClick = { toggleFullscreen(settledItem) },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .displayCutoutPadding()
                    .padding(12.dp),
            )
        }

        // Folded / fullscreen bottom-right button lives inline with the VideoPage
        // SeekBar row. In unfolded split view the single button is pinned to the
        // screen's bottom-right corner (visible whether the side menu is open
        // or collapsed).
        if (useSplitLayout && !fullscreenActive && !initialLoading && feedItems.isNotEmpty()) {
            FullscreenCornerButton(
                isFullscreen = false,
                enabled = settledCanFullscreen,
                onClick = { toggleFullscreen(settledItem) },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(12.dp),
            )
        }

        // Collapsed side menu: sleek vertical pull notch docked flush to the
        // right edge. It consumes its drag inside its own bounds (and excludes
        // the system Back gesture) so it never triggers the global menu.
        if (useSplitLayout && !fullscreenActive && !initialLoading &&
            InfoPanelMotionPolicy.shouldShowNotch(currentPanelFraction)
        ) {
            val notchWidth = InfoPanelMotionPolicy.NOTCH_WIDTH_DP.dp
            val notchHeight = InfoPanelMotionPolicy.NOTCH_HEIGHT_DP.dp
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
                shape = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .navigationBarsPadding()
                    .width(notchWidth)
                    .height(notchHeight)
                    .systemGestureExclusion()
                    .draggable(
                        state = panelDragState,
                        orientation = Orientation.Horizontal,
                        onDragStopped = { velocity -> settlePanel(velocity) },
                    )
                    .clickable { openPanel() }
                    .semantics { contentDescription = "Show side menu" },
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    // Three-dot vertical grip inside the notch.
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        repeat(3) {
                            Box(
                                modifier = Modifier
                                    .width(4.dp)
                                    .height(4.dp)
                                    .background(
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                                        CircleShape,
                                    ),
                            )
                        }
                    }
                }
            }
        }

        if (!fullscreenActive && debugMode && FeedDebug.isDebuggable(context)) {
            // Debug menu lives at the TOP (safe-inset aware) so the bottom
            // timebar/scrubber/caption/actions are never blocked.
            DebugFetchBottomBar(
                lines = DiscoveryDiagnosticsPolicy.bottomFetchSummary(
                    discoveryDiagnostics,
                    poolCountsBySource,
                ),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .onSizeChanged { debugBarHeightPx = it.height }
                    .statusBarsPadding()
                    .displayCutoutPadding()
                    .padding(start = 8.dp, end = 8.dp, top = 4.dp),
            )
        }

        if (!fullscreenActive && devOverlay && FeedDebug.isDebuggable(context)) {
            DiscoveryDebugOverlay(
                diagnostics = discoveryDiagnostics,
                onHide = {
                    FeedDebug.setDevOverlay(context, false)
                    devOverlay = false
                },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .displayCutoutPadding()
                    .padding(top = 84.dp, end = 8.dp),
            )
        }

        // Progressive Refeed / Menu regeneration status: visible ONLY while
        // the user-requested update is in flight, never on the normal feed.
        if (!fullscreenActive && RefeedUiPolicy.shouldShowUpdateChip(
                refeedRequested = refeedRequested,
                refeedPending = discoveryLedger.refeedPending,
            )
        ) {
            Surface(
                color = Color.Black.copy(alpha = 0.75f),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = if (cookStatus.running) 92.dp else 44.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    FredLoadingMascot(
                        size = 20.dp,
                        color = Color.White,
                    )
                    Text(
                        DiscoveryDiagnosticsPolicy.refeedStatusText(
                            discoveryDiagnostics,
                            activeSources,
                        ) ?: "Updating feed…",
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }

        // Automatic cook: a non-blocking chip while it runs, then a short
        // apply/review card. Playback is never interrupted.
        if (!fullscreenActive && cookStatus.running) {
            Surface(
                color = Color.Black.copy(alpha = 0.75f),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 44.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(start = 14.dp, end = 4.dp),
                ) {
                    FredLoadingMascot(
                        size = 20.dp,
                        color = Color.White,
                    )
                    Text(
                        cookStatus.message.ifBlank { "Cooking…" },
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                    )
                    TextButton(onClick = { cookService.cancel() }) {
                        Text("Cancel", color = Color.White)
                    }
                }
            }
        } else if (!fullscreenActive && cookStatus.proposal != null &&
            cookStatus.trigger == "automatic" &&
            cookStatus.autoApplyAt > 0
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 44.dp, start = 12.dp, end = 12.dp),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        "Cook finished - Apply, Review, or Cancel",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "The menu update applies automatically in a few seconds unless you act.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            onClick = { cookService.applyPending() },
                        ) { Text("Apply") }
                        TextButton(
                            onClick = {
                                cookService.reviewPending()
                                cookReviewOpen = true
                            },
                        ) { Text("Review") }
                        TextButton(
                            onClick = { cookService.discardProposal() },
                        ) { Text("Cancel") }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = menuOpen,
            enter = slideInHorizontally(initialOffsetX = { fullWidth -> fullWidth }),
            exit = slideOutHorizontally(targetOffsetX = { fullWidth -> fullWidth }),
            modifier = Modifier.fillMaxSize(),
        ) {
            MenuScreen(
                repository = repository,
                cookService = cookService,
                onOpenCookReview = {
                    cookService.reviewPending()
                    cookReviewOpen = true
                },
                onClose = { menuOpen = false },
                onRefeed = {
                    scope.launch {
                        // Progressive per-platform Refeed: menu/dials were
                        // already persisted by MenuScreen; each healthy source
                        // updates its own unplayed share as soon as it lands.
                        menuConfigDirty = false
                        refeedGenerationBefore = discoveryLedger.generation
                        refeedRequested = true
                        DiscoveryWorker.enqueueRefeed(context)
                        menuOpen = false
                        Log.i(
                            "FeederFeed",
                            "Refeed requested at generation ${refeedGenerationBefore}",
                        )
                        refreshFeedFilters(
                            requireReadySource = false,
                            enqueueDiscovery = false,
                        )
                    }
                },
                onConfigChanged = {
                    // Persist happened before this callback. Mark the menu
                    // dirty; regeneration starts when the sheet closes (or
                    // immediately via the Refeed button).
                    menuConfigDirty = true
                },
                onLanguagesChanged = {
                    // Language changes clear unplayed rows in the repository;
                    // the close handler starts progressive regeneration.
                    menuConfigDirty = true
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        AnimatedVisibility(
            visible = settingsOpen,
            enter = slideInHorizontally(initialOffsetX = { fullWidth -> fullWidth }),
            exit = slideOutHorizontally(targetOffsetX = { fullWidth -> fullWidth }),
            modifier = Modifier.fillMaxSize(),
        ) {
            SettingsSheet(
                storage = storage,
                repository = repository,
                onClose = { settingsOpen = false },
                onDiscoveryFiltersChanged = { onDiscoveryFiltersChanged() },
                onDebugModeChanged = { enabled ->
                    debugMode = enabled
                    Log.d("FeederFeed", "Debug mode toggled in place: $enabled")
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Review sheet for a pending cook (opened from the overlay chip).
        if (cookReviewOpen) {
            cookStatus.proposal?.let { proposal ->
                CookReviewSheet(
                    proposal = proposal,
                    busy = false,
                    onAccept = { review ->
                        cookReviewOpen = false
                        scope.launch { cookService.accept(proposal, review) }
                    },
                    onReject = {
                        cookReviewOpen = false
                        cookService.discardProposal()
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Long-press (or the ⋮ button) action sheet for the current video.
        actionItem?.let { item ->
            VideoActionSheet(
                item = item,
                isSaved = item.pageUrl in savedUrls,
                savedCount = savedLinks.size,
                onDismiss = { actionItem = null },
                onOpenSettings = {
                    actionItem = null
                    settingsOpen = true
                },
                onOpenSaved = {
                    actionItem = null
                    scope.launch {
                        val links = withContext(Dispatchers.IO) { repository.getSavedLinks() }
                        savedLinks = links
                        savedUrls = links.map { it.pageUrl }.toSet()
                        savedOpen = true
                    }
                },
                onToggleSave = {
                    val wasSaved = item.pageUrl in savedUrls
                    actionItem = null
                    scope.launch {
                        val updated = try {
                            withContext(Dispatchers.IO) {
                                if (wasSaved) {
                                    repository.removeSavedLink(item.pageUrl)
                                    repository.deletePinnedThumb(item.pageUrl)
                                } else {
                                    repository.saveLink(item)
                                }
                            }
                            true
                        } catch (error: Exception) {
                            Log.w(FEED_TAG, "Saved-link update failed for ${item.pageUrl}", error)
                            false
                        }
                        if (updated) {
                            savedUrls = if (wasSaved) {
                                savedUrls - item.pageUrl
                            } else {
                                savedUrls + item.pageUrl
                            }
                            savedLinks = withContext(Dispatchers.IO) {
                                repository.getSavedLinks()
                            }
                            savedUrls = savedLinks.map { it.pageUrl }.toSet()
                            toast(
                                context,
                                if (wasSaved) "Removed from saved" else "Saved on this device",
                            )
                        } else {
                            toast(context, "Couldn't update saved links")
                        }
                    }
                },
            )
        }

        if (savedOpen) {
            SavedVideosScreen(
                repository = repository,
                links = savedLinks,
                listState = savedListState,
                onLinksChanged = { refreshed ->
                    savedLinks = refreshed
                    savedUrls = refreshed.map { it.pageUrl }.toSet()
                },
                onClose = { savedOpen = false },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** One shared ExoPlayer for the whole feed + per-page resolution state. */
internal class FeedController(context: Context) {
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
    private var playRequestedAtMs: Long = 0L
    private var readyLoggedAtMs: Long = 0L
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

    var isBuffering by mutableStateOf(false)
    var playbackError by mutableStateOf<String?>(null)
    var isPlaying by mutableStateOf(true)
    /** Width/height aspect of the current video; used for fullscreen fill zoom. */
    var videoAspect by mutableStateOf(FullscreenZoomPolicy.DEFAULT_VIDEO_ASPECT)
        private set
    /** Actual reported video dimensions; 0 until ExoPlayer reports them. */
    var videoWidth by mutableStateOf(0)
        private set
    var videoHeight by mutableStateOf(0)
        private set

    init {
        // Application startup normally initializes the singleton first; this is
        // an idempotent fallback for hosts/tests that do not use FeederApplication.
        StreamResolver.initialize(context)
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                Log.d(
                    PLAYBACK_ERROR_TAG,
                    "playbackState=$playbackState pageUrl=$currentPageUrl " +
                        "isPlaying=${player.isPlaying} playWhenReady=${player.playWhenReady}",
                )
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    playbackError = null
                    val now = android.os.SystemClock.elapsedRealtime()
                    readyLoggedAtMs = now
                    Log.i(
                        PLAYBACK_ERROR_TAG,
                        "READY pageUrl=$currentPageUrl durationMs=${player.duration} " +
                            "exoLoadToReadyMs=${if (playRequestedAtMs > 0) now - playRequestedAtMs else 0}",
                    )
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
                    Log.w(
                        PLAYBACK_ERROR_TAG,
                        "ERROR pageUrl=$currentPageUrl streamUrl=$expectedStreamUrl " +
                            "code=${error.errorCode} message=${error.message}",
                    )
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
                    "onIsPlayingChanged=$playing pageUrl=$currentPageUrl " +
                        "state=${player.playbackState} playWhenReady=${player.playWhenReady}",
                )
                if (playing) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    Log.i(
                        PLAYBACK_ERROR_TAG,
                        "PLAYING pageUrl=$currentPageUrl streamUrl=$expectedStreamUrl " +
                            "positionMs=${player.currentPosition} durationMs=${player.duration} " +
                            "exoLoadToPlayingMs=${if (playRequestedAtMs > 0) now - playRequestedAtMs else 0}",
                    )
                }
                isPlaying = playing
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                    val ratio = videoSize.width * videoSize.pixelWidthHeightRatio /
                        videoSize.height
                    if (ratio.isFinite() && ratio > 0f) {
                        videoAspect = ratio
                    }
                } else {
                    videoWidth = 0
                    videoHeight = 0
                }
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
        resetPlayerTransform()
    }

    /** Applies the fullscreen zoom/pan directly to the shared PlayerView. */
    fun setPlayerTransform(scale: Float, translationX: Float, translationY: Float) {
        val view = activePlayerView ?: return
        view.pivotX = view.width / 2f
        view.pivotY = view.height / 2f
        view.scaleX = scale.takeIf { it.isFinite() } ?: 1f
        view.scaleY = scale.takeIf { it.isFinite() } ?: 1f
        view.translationX = translationX.takeIf { it.isFinite() } ?: 0f
        view.translationY = translationY.takeIf { it.isFinite() } ?: 0f
    }

    fun resetPlayerTransform() {
        setPlayerTransform(1f, 0f, 0f)
    }

    fun detachPlayerView(view: PlayerView) {
        if (view.player === player) {
            view.player = null
        }
        if (activePlayerView === view) {
            activePlayerView = null
        }
    }

    /**
     * Hides the shared SurfaceView while a WebView page (the TikTok embed
     * fallback) is on top of it: a SurfaceView draws in its own layer and
     * would otherwise cover the WebView regardless of view order.
     */
    fun setSurfaceVisible(visible: Boolean) {
        activePlayerView?.visibility = if (visible) {
            android.view.View.VISIBLE
        } else {
            android.view.View.INVISIBLE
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

        if (currentPage != page) {
            // Keep the feed-level zoom stage/extraScale; the next clip reports
            // its own dimensions and computes its own exact fillRatio.
            videoWidth = 0
            videoHeight = 0
            videoAspect = FullscreenZoomPolicy.DEFAULT_VIDEO_ASPECT
        }
        currentPage = page
        currentPageUrl = stream.pageUrl
        expectedStreamUrl = streamUrl
        currentHeaders = headers
        playbackError = null
        playRequestedAtMs = android.os.SystemClock.elapsedRealtime()
        readyLoggedAtMs = 0L
        Log.i(
            PLAYBACK_ERROR_TAG,
            "PLAY_REQUEST page=$page url=${stream.pageUrl} " +
                "resolveQueueWaitMs=${stream.resolveQueueWaitMs} resolveExecMs=${stream.resolveExecMs} " +
                "pid=${stream.subprocessId.ifBlank { "-" }}",
        )

        try {
            // Build the HTTP factory for this item so User-Agent, Cookie,
            // Referer, and any other yt-dlp headers are scoped to this source.
            // The wrapper keeps ordinary CDNs on plain requests while splitting
            // YouTube's `rqh=1` adaptive streams into bounded Range chunks.
            val httpFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(headers["User-Agent"] ?: defaultUserAgent)
                .setDefaultRequestProperties(headers)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10_000)
                .setReadTimeoutMs(15_000)
            val dataSourceFactory = BoundedRangeDataSourceFactory(httpFactory)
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

    /**
     * Turns a hung buffering state into a normal runtime playback error so
     * the screen's zero-error recovery path removes/skips the page. Offline
     * waits are handled by the error effect (it replays instead of skipping).
     */
    fun reportStallTimeout() {
        if (playbackError == null) {
            playbackError = "Video took too long to load"
            if (player.playbackState != Player.STATE_IDLE) {
                player.stop()
            }
        }
    }

    /** Re-attempts the same validated stream after a transient outage. */
    fun replay(page: Int, stream: ResolvedStream) {
        currentPage = -1
        playbackError = null
        play(page, stream)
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
        Log.i(PLAYBACK_ERROR_TAG, "SEEK positionMs=$positionMs page=${currentPageUrl.orEmpty()}")
        player.seekTo(positionMs)
    }

    fun release() {
        activePlayerView?.player = null
        activePlayerView = null
        player.release()
    }
}

/** Applies feed-level zoom/pan to the shared PlayerView without parent recomposition. */
@Composable
private fun ApplyPlayerZoom(
    feed: FeedController,
    zoomState: androidx.compose.runtime.State<FullscreenZoomPolicy.ZoomState>,
    fullscreenActive: Boolean,
    viewportW: Float,
    viewportH: Float,
) {
    val state = zoomState.value
    val videoW = feed.videoWidth.toFloat()
    val videoH = feed.videoHeight.toFloat()
    androidx.compose.runtime.SideEffect {
        if (!fullscreenActive) {
            feed.setPlayerTransform(1f, 0f, 0f)
            return@SideEffect
        }
        val fill = FullscreenZoomPolicy.fillRatio(viewportW, viewportH, videoW, videoH)
        val clamped = FullscreenZoomPolicy.clampPan(state, viewportW, viewportH, videoW, videoH)
        feed.setPlayerTransform(
            FullscreenZoomPolicy.effectiveScale(clamped, fill),
            clamped.panX,
            clamped.panY,
        )
    }
}

@Composable
private fun FeedPager(
    feed: FeedController,
    pagerState: PagerState,
    items: List<FeedItem>,
    placeholderCount: Int,
    resolvedStreams: Map<String, ResolvedStream>,
    embedPostIds: Map<String, String>,
    forceEmbed: Boolean,
    repository: FeedRepository,
    showOverlay: Boolean,
    fullscreenActive: Boolean,
    debugMode: Boolean,
    eatenUrls: MutableSet<String>,
    onLongPress: (FeedItem) -> Unit,
    onEaten: () -> Unit,
    onFullscreen: (FeedItem) -> Unit,
    onEmbedFailed: (FeedItem) -> Unit,
    onEmbedOutcome: (success: Boolean, transient: Boolean) -> Unit,
    onPinchStart: () -> Unit = {},
    onPinchEnd: () -> Unit = {},
    onPinch: (zoomChange: Float, panX: Float, panY: Float) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    val coroutineScope = rememberCoroutineScope()
    // On Android, PointerInputChange.scrollDelta is measured in mouse-wheel tick units
    // (typically ±1.0 per notch), NOT pixels. One accumulated tick unit == one page flip.
    // The accumulator also lets sub-tick trackpad deltas add up to a full page.
    val wheelTickThreshold = 1f
    var scrollAccumulator by remember { mutableFloatStateOf(0f) }

    Box(modifier = modifier.fillMaxSize()) {
        VerticalPager(
            state = pagerState,
            beyondViewportPageCount = 1,
            userScrollEnabled = FullscreenModePolicy.pagerScrollEnabled(fullscreenActive),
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
            // feedItems can shrink when a runtime playback error is quarantined;
            // the pager may still ask for the old index for one frame.
            val item = items.getOrNull(page)
            if (item == null) {
                if (page < items.size + placeholderCount) {
                    SkeletonPage(modifier = Modifier.fillMaxSize())
                }
                return@VerticalPager
            }
            VideoPage(
                item = item,
                stream = resolvedStreams[item.pageUrl],
                embedPostId = embedPostIds[item.pageUrl]
                    ?: if (forceEmbed && item.source == "TIKTOK") {
                        TikTokEmbedPolicy.postId(item.pageUrl)
                    } else {
                        null
                    },
                isActive = page == pagerState.settledPage,
                feed = feed,
                repository = repository,
                showOverlay = showOverlay,
                fullscreenActive = fullscreenActive,
                debugMode = debugMode,
                eatenUrls = eatenUrls,
                onLongPress = onLongPress,
                onEaten = onEaten,
                onFullscreen = { onFullscreen(item) },
                onEmbedFailed = onEmbedFailed,
                onEmbedOutcome = onEmbedOutcome,
                onPinchStart = onPinchStart,
                onPinchEnd = onPinchEnd,
                onPinch = onPinch,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * Slice 8: lightweight loading placeholder page shown while the next validated
 * candidate resolves. Never renders an error, only pulsing skeleton bars.
 */
@Composable
private fun SkeletonPage(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "feedSkeleton")
    val alpha by transition.animateFloat(
        initialValue = 0.12f,
        targetValue = 0.32f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "skeletonAlpha",
    )
    Box(modifier = modifier.background(Color.Black)) {
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.72f)
                    .height(16.dp)
                    .background(Color.White.copy(alpha = alpha), RoundedCornerShape(4.dp)),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.45f)
                    .height(12.dp)
                    .background(Color.White.copy(alpha = alpha), RoundedCornerShape(4.dp)),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.9f)
                    .height(10.dp)
                    .background(Color.White.copy(alpha = alpha), RoundedCornerShape(4.dp)),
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
            view.clipChildren = true
            (view.parent as? android.view.ViewGroup)?.clipChildren = true
            feed.attachPlayerView(view)
        },
        modifier = modifier.clipToBounds(),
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
    progress: Float,
    durationMs: Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    var isSeeking by remember { mutableStateOf(false) }
    var seekValue by remember { mutableFloatStateOf(0f) }

    Slider(
        value = if (isSeeking) seekValue else progress.coerceIn(0f, 1f),
        onValueChange = { value ->
            isSeeking = true
            seekValue = value
            onSeek((value * durationMs.toFloat()).toLong().coerceIn(0L, durationMs))
        },
        onValueChangeFinished = {
            isSeeking = false
            onSeek((seekValue * durationMs.toFloat()).toLong().coerceIn(0L, durationMs))
        },
        enabled = durationMs > 0,
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
    )
}

/** The centered "paused" triangle shared by the ExoPlayer and embed paths. */
@Composable
internal fun PlayAffordance(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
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

@Composable
private fun VideoPage(
    item: FeedItem,
    stream: ResolvedStream?,
    embedPostId: String?,
    isActive: Boolean,
    feed: FeedController,
    repository: FeedRepository,
    showOverlay: Boolean,
    fullscreenActive: Boolean,
    debugMode: Boolean,
    eatenUrls: MutableSet<String>,
    onLongPress: (FeedItem) -> Unit,
    onEaten: () -> Unit,
    onFullscreen: () -> Unit,
    onEmbedFailed: (FeedItem) -> Unit,
    onEmbedOutcome: (success: Boolean, transient: Boolean) -> Unit,
    onPinchStart: () -> Unit = {},
    onPinchEnd: () -> Unit = {},
    onPinch: (zoomChange: Float, panX: Float, panY: Float) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val vibrator: android.os.Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager)
            ?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        (context.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator)
    }
    val haptics = LocalHapticFeedback.current
    // pointerInput(Unit) intentionally keeps one gesture session per page, so
    // read the latest active state through rememberUpdatedState instead of a
    // stale captured Boolean.
    val currentIsActive by rememberUpdatedState(isActive)

    // C5 embed fallback state. The WebView exists only while this page is
    // active; the reported position feeds the scrub bar only.
    // Stages: 0 = player/v1, 1 = embed/v2 (protocol undocumented),
    // 2 = embed/v2 loaded (shown without events, no scrub bar).
    var embedReady by remember(embedPostId) { mutableStateOf(false) }
    var embedStage by remember(embedPostId) { mutableStateOf(0) }
    var embedPlaying by remember(embedPostId) { mutableStateOf(false) }
    var embedPositionMs by remember(embedPostId) { mutableStateOf(0L) }
    var embedDurationMs by remember(embedPostId) { mutableStateOf(0L) }
    val embedHandle = remember(embedPostId) { mutableStateOf<TikTokEmbedHandle?>(null) }
    val currentEmbedPostId by rememberUpdatedState(embedPostId)
    val currentEmbedPlaying by rememberUpdatedState(embedPlaying)
    val currentEmbedHandle by rememberUpdatedState(embedHandle.value)

    // player/v1 promises a ready event; embed/v2 does not, so it only needs the
    // page to load. A dead surface is quarantined, never shown as an error.
    LaunchedEffect(embedPostId, isActive, embedStage) {
        if (embedPostId == null || !isActive) return@LaunchedEffect
        when (embedStage) {
            0 -> {
                delay(8_000)
                if (!embedReady) {
                    Log.w(FEED_TAG, "player/v1 not ready; trying embed/v2 for ${item.pageUrl}")
                    embedStage = 1
                    embedHandle.value?.load(TikTokEmbedPolicy.embedV2Url(embedPostId))
                }
            }
            1 -> {
                delay(15_000)
                if (embedStage == 1) {
                    Log.w(FEED_TAG, "TikTok embeds never loaded; skipping ${item.pageUrl}")
                    onEmbedOutcome(false, false)
                    onEmbedFailed(item)
                }
            }
        }
    }

    // Only the active page polls playback progress, so off-screen pages do no
    // periodic recomposition while the user scrolls. Also pauses in background.
    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(isActive, feed, lifecycleOwner) {
        if (!isActive) {
            progress = 0f
            return@LaunchedEffect
        }
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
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
    }

    // Eat state: whether this video has already been eaten.
    var isEaten by remember { mutableStateOf(false) }
    LaunchedEffect(item.pageUrl) {
        scope.launch {
            isEaten = repository.isEaten(item.pageUrl)
        }
    }

    // ------------------------------------------------------------------
    // Food emoji particles (Phase 2.5a — Eating Interaction)
    // Each double-tap spawns a particle exactly at the tap position. It pops
    // up fast in a random direction, decelerates to its peak, then falls to
    // the bottom of the screen with drag-limited acceleration (terminal
    // velocity) — ballistic motion with air drag, so it feels physical.
    // ------------------------------------------------------------------

    /** Food emoji pool — a random food emoji pops wherever you double-tap. */
    val FOOD_EMOJI_POOL = listOf(
        "🍕", "🍔", "🍩", "🍟", "🌮", "🍣", "🍦", "🍿", "🍎", "🍐", "🍊", "🍋", "🍌", "🍉", "🍇", "🍓",
        "🫐", "🍈", "🍒", "🍑", "🍍", "🥥", "🥝", "🍅", "🍆", "🥑", "🥦", "🥬", "🥒", "🌶️", "🌽", "🥕",
        "🥔", "🍠", "🥐", "🥖", "🥨", "🧀", "🥚", "🍳", "🧈", "🥞", "🧇", "🥯", "🥪", "🌭", "🍝", "🍜",
    )

    /** One emoji particle spawned on a double-tap at the exact tap position. */
    data class EmojiParticle(
        val id: String,
        val emoji: String,
        /** Tap position in px, relative to this page's top-left corner. */
        val x: Float,
        val y: Float,
        /** Initial horizontal velocity in px/s — random sideways direction. */
        val vx: Float,
        /** Initial vertical velocity in px/s — negative, so the emoji pops upward. */
        val vy: Float,
        /** Gravity in px/s² — drives the fall. */
        val gravity: Float,
        /** Air drag coefficient in 1/s — limits fall speed to a terminal velocity. */
        val drag: Float,
        /** Random size multiplier so spammed emojis don't stack identically. */
        val sizeScale: Float,
        /** Small random tilt component in degrees, mixed with the pop direction. */
        val rotation: Float,
    )

    /** Active emoji particles currently animating on screen. */
    val emojiParticles = remember { mutableStateListOf<EmojiParticle>() }

    /** Height of this page in px — particles fall past this to leave the screen. */
    var containerHeightPx by remember { mutableIntStateOf(0) }

    /** Spawn a new emoji particle exactly at [position] (px from the page's top-left). */
    fun spawnEmoji(emoji: String, position: Offset) {
        val particle = EmojiParticle(
            id = UUID.randomUUID().toString(),
            emoji = emoji,
            x = position.x,
            y = position.y,
            // Random launch velocity — fast and high pop, mostly upward with a
            // random sideways component; strong gravity + air drag make the
            // fall accelerate quickly toward terminal velocity.
            vx = (Random.nextFloat() - 0.5f) * 700f,       // -350..+350 px/s
            vy = -(1300f + Random.nextFloat() * 700f),     // -2000..-1300 px/s (up)
            gravity = 3800f + Random.nextFloat() * 1600f,  // 3800..5400 px/s²
            drag = 1.2f + Random.nextFloat() * 0.8f,       // 1.2..2.0 /s
            sizeScale = 0.8f + Random.nextFloat() * 0.45f, // 0.8..1.25
            rotation = (Random.nextFloat() - 0.5f) * 50f,  // ±25°
        )
        emojiParticles.add(particle)
        // Remove after animation completes
        scope.launch {
            delay(2000)
            emojiParticles.removeIf { it.id == particle.id }
        }
        try {
            vibrator?.vibrate(
                android.os.VibrationEffect.createOneShot(
                    40L,
                    android.os.VibrationEffect.DEFAULT_AMPLITUDE,
                ),
            )
        } catch (e: Exception) {
            // Vibration permission not granted; silently skip.
        }
    }

    val source = sourceFromName(item.source)

    // Discovery metadata is merged with extractor metadata; prefer the fresher
    // stream values when present and fall back to whatever discovery knew.
    val displayTitle = stream?.title
        ?.takeIf { it.isNotBlank() && it != "(untitled)" }
        ?: item.title
    val displayCreator = stream?.creator
        ?.takeIf { it.isNotBlank() && it != "Unknown" && it != "Unknown creator" }
        ?: item.creator
    val displayDuration = stream?.durationSec?.takeIf { it > 0 } ?: item.durationSec
    // Counts/description are already merged into the FeedItem when the stream
    // is validated (VideoMetadata.merge), so read the merged row directly.
    val displayViewCount = item.viewCount
    val displayLikeCount = item.likeCount
    val displayDescription = item.description

    /** Handles a double-tap (eat): emoji overlay at [position], haptics, persistence. */
    fun handleEat(emoji: String, position: Offset) {
        spawnEmoji(emoji, position)
        scope.launch {
            try {
                repository.recordEat(item, stream, foodEmoji = emoji)
                eatenUrls.add(item.pageUrl)
                isEaten = true
                onEaten()
            } catch (error: Exception) {
                // Storage full/unavailable: never crash the feed for a signal
                // that could not be persisted.
                Log.w(FEED_TAG, "Could not record eat for ${item.pageUrl}", error)
            }
        }
    }

    // Tap timing state — detectTapGestures reliably detects double-taps.
    var lastTapTime by remember { mutableStateOf(0L) }
    var lastTapPosition by remember { mutableStateOf(Offset.Zero) }
    var pendingTapJob by remember { mutableStateOf<Job?>(null) }
    var pinchInProgress by remember { mutableStateOf(false) }
    var lastPinchEndMs by remember { mutableStateOf(0L) }

    Box(
        modifier = modifier
            // Track page height so particles can fall past the bottom edge.
            .onGloballyPositioned { containerHeightPx = it.size.height },
    ) {
        // C5: the embed WebView renders only for the active page (one at a time).
        // It sits under every Compose control; the gesture layer below handles
        // taps because a WebView would consume touches first.
        if (embedPostId != null && isActive) {
            TikTokEmbedPlayer(
                postId = embedPostId,
                onReady = {
                    if (!embedReady) {
                        embedReady = true
                        onEmbedOutcome(true, false)
                        Log.i(FEED_TAG, "TikTok embed ready ${item.pageUrl}")
                    }
                },
                onState = { state ->
                    embedPlaying = state == 1
                    if (state == 0) embedPlaying = false
                },
                onTime = { position, duration ->
                    // Scrub bar only - never a preference signal.
                    embedPositionMs = position
                    if (duration > 0) embedDurationMs = duration
                },
                onError = { code, detail ->
                    Log.w(FEED_TAG, "TikTok embed error $code for ${item.pageUrl}: $detail")
                    if (code == 2005) {
                        // Throttled: both surfaces share the same API, so back
                        // the whole embed tier off instead of retrying per page.
                        // Transient: it may back off but never disables the tier.
                        onEmbedOutcome(false, true)
                        onEmbedFailed(item)
                    } else if (embedStage == 0) {
                        // Any other player failure: try the embed/v2 surface.
                        embedStage = 1
                        embedHandle.value?.load(TikTokEmbedPolicy.embedV2Url(embedPostId))
                    }
                },
                onPageLoaded = { url ->
                    // embed/v2 has no documented message protocol: a loaded
                    // page is accepted as-is (autoplay, eat gesture, no scrub).
                    if (url.contains("/embed/v2/") && embedStage == 1) {
                        embedStage = 2
                        onEmbedOutcome(true, false)
                        Log.i(FEED_TAG, "TikTok embed/v2 loaded ${item.pageUrl}")
                    }
                },
                onHandle = { embedHandle.value = it },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Emoji particles render regardless of overlay/active state, so a
        // double-tap emoji is always visible — even if the user swipes to the
        // next page mid-animation or the split layout hides the overlay.
        for (particle in emojiParticles) {
            key(particle.id) {
                // Drive 0 → 1 ourselves with an explicit Animatable.
                // animateFloatAsState(targetValue = 1f) starts AT 1f on first
                // composition and never animates (verified in animation-core
                // source), which rendered the particle at alpha 0 = invisible.
                val anim = remember { Animatable(0f) }
                LaunchedEffect(particle.id) {
                    anim.animateTo(1f, animationSpec = tween(durationMillis = 2000))
                }
                // Read in composition so the particle recomposes every frame and
                // the animation is guaranteed to advance. tween is linear, so p
                // advances in real time and t below is true elapsed seconds.
                val p = anim.value
                val t = p * 2f // seconds since spawn

                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        // Anchor the glyph at the exact tap position; the
                        // graphicsLayer below centers it on the tap via size/2.
                        // wrapContentSize (no fixed 56.dp box) so the glyph is
                        // never clipped, no matter the font scale.
                        .offset { IntOffset(particle.x.roundToInt(), particle.y.roundToInt()) }
                        .wrapContentSize(),
                ) {
                    Text(
                        text = particle.emoji,
                        style = MaterialTheme.typography.displaySmall.copy(
                            fontSize = 56.sp * particle.sizeScale,
                            lineHeight = 56.sp * particle.sizeScale * 1.3f,
                        ),
                        modifier = Modifier.graphicsLayer {
                            // Ballistic motion WITH air drag: v' = g - k·v, so the
                            // emoji pops up fast, decelerates to its peak, then
                            // falls with speed increasing toward terminal velocity
                            // g/k — physical, not a scripted straight-line fall.
                            val k = particle.drag
                            val decay = exp((-k * t).toDouble()).toFloat() // e^(-k·t)
                            val dx = particle.vx * (1f - decay) / k
                            val dy = (particle.gravity / k) * t +
                                (particle.vy - particle.gravity / k) * (1f - decay) / k
                            translationX = dx - size.width / 2f
                            translationY = dy - size.height / 2f
                            // Snappy pop, not a pull-up: visible immediately at
                            // ~75% size, then a fast overshoot to ~110% within the
                            // first ~7% of the flight before settling at 100%.
                            val popEased = easeOutBack((p / 0.07f).coerceIn(0f, 1f))
                            val s = maxOf(popEased, 0.75f)
                            scaleX = s
                            scaleY = s
                            // Tilt into the pop direction: proportional to the
                            // drag-decayed horizontal velocity, so popping left
                            // leans left (and right leans right), straightening
                            // back up as the sideways motion dies out on the fall.
                            rotationZ = (particle.vx * 0.06f + particle.rotation * 0.2f) * decay
                            // Fade out as it passes the bottom edge of the screen.
                            val bottomY = (containerHeightPx.takeIf { it > 0 } ?: 2000) + 120f
                            val yPos = particle.y + dy
                            alpha = when {
                                yPos <= bottomY - 120f -> 1f
                                yPos >= bottomY + 40f -> 0f
                                else -> 1f - (yPos - (bottomY - 120f)) / 160f
                            }
                        },
                    )
                }
            }
        }

        if (!isActive) return@Box

        // Transparent gesture layer: above the WebView (which would consume
        // touches itself) and below the interactive overlay controls.
        // Tap-to-pause on single tap, eat on double-tap, actions on long press.
        // Stable key (Unit) so the pointer session never restarts on
        // recomposition; rememberUpdatedState carries the latest values.
        Box(
            modifier = Modifier
                .matchParentSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        // onTap receives the exact tap Offset in this Compose version.
                        onTap = { offset ->
                            if (currentIsActive && !pinchInProgress &&
                                System.currentTimeMillis() - lastPinchEndMs > 500L
                            ) {
                                val now = System.currentTimeMillis()
                                val timeSinceLastTap = now - lastTapTime
                                lastTapTime = now
                                lastTapPosition = offset

                                // Cancel any pending single-tap (pause) action.
                                pendingTapJob?.cancel()

                                if (timeSinceLastTap > 0 && timeSinceLastTap <= DOUBLE_TAP_WINDOW_MS) {
                                    // Double-tap detected → eat exactly where tapped.
                                    val emoji = FOOD_EMOJI_POOL.random(Random)
                                    handleEat(emoji, lastTapPosition)
                                } else {
                                    // Wait to see if a second tap arrives before
                                    // treating this as a single tap (pause/play).
                                    pendingTapJob = scope.launch {
                                        delay(DOUBLE_TAP_WINDOW_MS)
                                        pendingTapJob = null
                                        if (currentIsActive) {
                                            if (currentEmbedPostId != null) {
                                                val handle = currentEmbedHandle
                                                if (currentEmbedPlaying) {
                                                    handle?.send("pause")
                                                } else {
                                                    handle?.send("play")
                                                }
                                            } else {
                                                feed.player.playWhenReady =
                                                    !feed.player.playWhenReady
                                            }
                                        }
                                    }
                                }
                            }
                        },
                        onLongPress = {
                            if (currentIsActive) {
                                // A pending single tap must not pause the video
                                // underneath the action sheet.
                                pendingTapJob?.cancel()
                                pendingTapJob = null
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onLongPress(item)
                            }
                        },
                    )
                }
                // Fullscreen two-finger pinch/pan: consumes multi-touch events
                // so the pager/tap/long-press/menu never fire; single-finger
                // events are left untouched so vertical pager scrolling works
                // even while filled or free-zoomed.
                .pointerInput(fullscreenActive) {
                    if (!fullscreenActive) return@pointerInput
                    awaitEachGesture {
                        var pinchActive = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressedCount = event.changes.count { it.pressed }
                            if (!pinchActive && pressedCount >= 2) {
                                pinchActive = true
                                pinchInProgress = true
                                pendingTapJob?.cancel()
                                pendingTapJob = null
                                onPinchStart()
                                event.changes.forEach { it.consume() }
                            } else if (pinchActive) {
                                if (pressedCount >= 2) {
                                    val zoomChange = event.calculateZoom()
                                    val panChange = event.calculatePan()
                                    event.changes.forEach { it.consume() }
                                    onPinch(zoomChange, panChange.x, panChange.y)
                                } else {
                                    event.changes.forEach { it.consume() }
                                }
                            }
                            val anyPressed = event.changes.any { it.pressed }
                            if (!anyPressed) {
                                if (pinchActive) {
                                    pinchInProgress = false
                                    lastPinchEndMs = System.currentTimeMillis()
                                    onPinchEnd()
                                }
                                break
                            }
                        }
                    }
                },
        )

        // Fullscreen strict zero-chrome contract: no loading/pause affordance
        // or resting status icon over the video.
        if (!fullscreenActive) {
            if (embedPostId != null) {
                if (!embedReady) {
                    FredLoadingOverlay(
                        modifier = Modifier.fillMaxSize(),
                        mascotSize = 72.dp,
                    )
                } else if (!embedPlaying) {
                    PlayAffordance(Modifier.align(Alignment.Center))
                }
            } else if (stream == null) {
                // Only shown transiently while the next validated item resolves.
                FredLoadingOverlay(
                    modifier = Modifier.fillMaxSize(),
                    mascotSize = 72.dp,
                )
            } else {
                if (feed.isBuffering || feed.playbackError != null) {
                    FredLoadingOverlay(
                        modifier = Modifier.fillMaxSize(),
                        mascotSize = 72.dp,
                    )
                }
                // Errors are never rendered: FeedController reports them and the
                // screen silently quarantines + skips the item.
                if (!feed.isPlaying && !feed.isBuffering && feed.playbackError == null) {
                    // Paused: play affordance in the center.
                    PlayAffordance(Modifier.align(Alignment.Center))
                }
            }
        }

        if (showOverlay) {
            val topBadgePadding = if (debugMode) 92.dp else 12.dp
            SourceBadge(
                source,
                Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .displayCutoutPadding()
                    .padding(start = 12.dp, top = topBadgePadding),
            )

            // "Eaten" badge: shows once the user has double-tapped this video.
            if (isEaten) {
                Text(
                    text = "🍽️ Eaten",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .displayCutoutPadding()
                        .padding(end = 12.dp, top = topBadgePadding)
                        .background(Color.Black.copy(alpha = 0.6f), CircleShape),
                )
            }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .navigationBarsPadding()
                    .padding(16.dp),
            ) {
                if (stream != null || embedPostId != null) {
                    Text(
                        text = displayTitle,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    StatsLine(
                        viewCount = displayViewCount,
                        likeCount = displayLikeCount,
                        publishedAt = item.publishedAt,
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        text = VideoMetadata.creatorDurationLine(
                            creator = displayCreator,
                            durationSec = displayDuration,
                        ),
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subredditLine = VideoMetadata.redditSubredditLine(
                        source = item.source,
                        pageUrl = item.pageUrl,
                    )
                    if (subredditLine.isNotBlank()) {
                        Text(
                            text = subredditLine,
                            color = Color.White.copy(alpha = 0.78f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    ExpandableDescription(
                        text = displayDescription,
                        collapsedMaxLines = 2,
                        textColor = Color.White.copy(alpha = 0.8f),
                        accentColor = Color.White,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    // Discovery query at the bottom, directly above the SeekBar
                    // row so expanding descriptions can never hide it.
                    val queryLine = VideoMetadata.discoveryQueryLine(item.discoveryQuery)
                    if (queryLine.isNotBlank()) {
                        Text(
                            text = queryLine,
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    // Bottom row: Scrubbing slider + single bottom-right
                    // fullscreen toggle (48dp touch target, inline at the
                    // right end, clear of the navigation pill).
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (embedPostId != null) {
                            if (embedDurationMs > 0) {
                                SeekableScrubBar(
                                    progress = embedPositionMs.toFloat() / embedDurationMs,
                                    durationMs = embedDurationMs,
                                    onSeek = { ms -> embedHandle.value?.send("seekTo", ms / 1000.0) },
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                Box(modifier = Modifier.weight(1f))
                            }
                        } else {
                            SeekableScrubBar(
                                progress = progress,
                                durationMs = feed.player.duration,
                                onSeek = { feed.seekTo(it) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (fullscreenActive || (stream != null && embedPostId == null)) {
                            FullscreenToggleButton(
                                isFullscreen = fullscreenActive,
                                onClick = onFullscreen,
                                modifier = Modifier.size(48.dp),
                            )
                        }
                    }
                } else {
                    Text(
                        text = item.pageUrl,
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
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

/** Single bottom-right fullscreen toggle with a >=48dp touch target. */
@Composable
private fun FullscreenToggleButton(
    isFullscreen: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.45f), CircleShape)
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = if (isFullscreen) "Exit fullscreen" else "Fullscreen"
            },
        contentAlignment = Alignment.Center,
    ) {
        FullscreenGlyph(
            modifier = Modifier.size(22.dp),
            tint = Color.White,
        )
    }
}

/** Unfolded split-view single fullscreen toggle anchored bottom-right. */
@Composable
private fun FullscreenCornerButton(
    isFullscreen: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(48.dp)
            .background(
                Color.Black.copy(alpha = if (enabled) 0.62f else 0.3f),
                CircleShape,
            )
            .clickable(enabled = enabled, onClick = onClick)
            .semantics {
                contentDescription = if (isFullscreen) "Exit fullscreen" else "Fullscreen"
            },
        contentAlignment = Alignment.Center,
    ) {
        FullscreenGlyph(
            modifier = Modifier.size(22.dp),
            tint = Color.White.copy(alpha = if (enabled) 1f else 0.4f),
        )
    }
}

/** Right pane on Medium/Expanded screens: current item info + algorithm panel placeholder. */
@Composable
private fun InfoPanel(
    feed: FeedController,
    pagerState: PagerState,
    items: List<FeedItem>,
    resolvedStreams: Map<String, ResolvedStream>,
    breakdowns: Map<String, CurationBreakdown>,
    debugBarVisible: Boolean,
    debugBarHeightDp: Float,
    onAction: (FeedItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val page = pagerState.settledPage.coerceIn(0, (items.size - 1).coerceAtLeast(0))
    val item = items.getOrNull(page) ?: return
    val source = sourceFromName(item.source)
    val total = items.size
    val stream = resolvedStreams[item.pageUrl]
    val displayTitle = stream?.title
        ?.takeIf { it.isNotBlank() && it != "(untitled)" }
        ?: item.title
    val displayCreator = stream?.creator
        ?.takeIf { it.isNotBlank() && it != "Unknown" && it != "Unknown creator" }
        ?: item.creator
    val displayDuration = stream?.durationSec?.takeIf { it > 0 } ?: item.durationSec
    // Counts/description are already merged into the FeedItem when the stream
    // is validated (VideoMetadata.merge), so read the merged row directly.
    val displayViewCount = item.viewCount
    val displayLikeCount = item.likeCount
    val displayDescription = item.description

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .verticalScroll(rememberScrollState())
            .padding(
                start = 16.dp,
                end = 16.dp,
                bottom = 16.dp,
                // Dynamic clearance below the measured top debug bar (never a
                // hardcoded dp): follows collapsed/expanded bar state and font
                // scale; zero extra spacer when debug mode is OFF.
                top = InfoPanelMotionPolicy.panelTopPaddingDp(
                    debugBarVisible = debugBarVisible,
                    measuredDebugBarHeightDp = debugBarHeightDp,
                ).dp,
            ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SourceBadge(source)
            Text(
                text = "Item ${page + 1} of $total",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
            )
        }

        if (stream == null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FredLoadingMascot(
                    size = 20.dp,
                    color = LocalContentColor.current,
                )
                Text("Loading video…", style = MaterialTheme.typography.titleMedium)
            }
        } else {
            Text(displayTitle, style = MaterialTheme.typography.titleMedium)
            StatsLine(
                viewCount = displayViewCount,
                likeCount = displayLikeCount,
                publishedAt = item.publishedAt,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
            Text(
                text = "by " + VideoMetadata.creatorDurationLine(displayCreator, displayDuration),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val subredditLine = VideoMetadata.redditSubredditLine(
                source = item.source,
                pageUrl = item.pageUrl,
            )
            if (subredditLine.isNotBlank()) {
                Text(
                    text = subredditLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.sourceLabel.isNotBlank() || item.discoveryQuery.isNotBlank()) {
                Text(
                    text = "Discovery query: \"${item.sourceLabel.ifBlank { item.discoveryQuery }}\"",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ExpandableDescription(
                text = displayDescription,
                collapsedMaxLines = 3,
                textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                accentColor = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Text("Original link", style = MaterialTheme.typography.labelMedium)
        Text(
            text = item.pageUrl,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Button(
                onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.pageUrl)))
                    } catch (error: Exception) {
                        Log.w(FEED_TAG, "No app can open ${item.pageUrl}", error)
                        toast(context, "Couldn't open the original link")
                    }
                },
                modifier = Modifier.weight(1f),
            ) {
                Text("Open original", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(
                onClick = { onAction(item) },
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    "Actions",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
        }

        // Phase 2.9e: explainable match breakdown for the current page.
        // The numbers come from the breakdown that actually ordered this page
        // (including its exploration draw), not a fresh recomputation.
        CurationBreakdownCard(breakdowns[item.pageUrl])
    }
}

/**
 * Algorithm transparency card: the actual composite-score components that
 * ordered the current page. Explicit signals only (menu, dials, public
 * metadata) - nothing here exposes a hidden engagement metric.
 */
@Composable
private fun CurationBreakdownCard(breakdown: CurationBreakdown?) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Why this video", style = MaterialTheme.typography.titleSmall)
            if (breakdown == null) {
                Text(
                    text = "Re-resolving this page; its match breakdown is not in memory.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }
            LinearProgressIndicator(
                progress = { breakdown.score.toFloat().coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = "Curation score ${breakdown.scorePercent()} / 100 · ${breakdown.compactLine()}",
                style = MaterialTheme.typography.labelMedium,
            )
            breakdown.reasons().forEach { reason ->
                Text(
                    text = "• $reason",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Subtle universal stats line: views and likes, whichever the platform exposes. */
@Composable
private fun StatsLine(
    viewCount: Long,
    likeCount: Long,
    publishedAt: Long = 0L,
    color: Color,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    val text = VideoMetadata.statsText(viewCount, likeCount, publishedAt)
    if (text.isNotBlank()) {
        Text(
            text = text,
            color = color,
            style = style,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
}

/**
 * Description preview that never covers the video: two/three lines collapsed,
 * with a Show more / Show less control only when the text actually overflows.
 */
@Composable
private fun ExpandableDescription(
    text: String,
    collapsedMaxLines: Int,
    textColor: Color,
    accentColor: Color,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    val cleaned = remember(text) { VideoMetadata.cleanDescription(text) }
    if (cleaned.isBlank()) return
    var expanded by rememberSaveable(cleaned) { mutableStateOf(false) }
    var hasOverflow by remember(cleaned) { mutableStateOf(false) }
    val scrollState = rememberScrollState()

    Column(modifier = modifier) {
        if (expanded) {
            // Expanded descriptions scroll inside a bounded container so they
            // can never push the protected profile/query header or controls
            // out of bounds.
            Box(
                modifier = Modifier
                    .heightIn(max = 140.dp)
                    .verticalScroll(scrollState),
            ) {
                Text(
                    text = cleaned,
                    color = textColor,
                    style = style,
                )
            }
        } else {
            Text(
                text = cleaned,
                color = textColor,
                style = style,
                maxLines = collapsedMaxLines,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layout ->
                    hasOverflow = layout.hasVisualOverflow
                },
            )
        }
        if (hasOverflow || expanded) {
            TextButton(
                onClick = { expanded = !expanded },
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.heightIn(min = 28.dp),
            ) {
                Text(
                    text = if (expanded) "Show less" else "Show more",
                    color = accentColor,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

/**
 * Long-press sheet for one video: share, copy, save on device, or open the
 * platform's web downloader with the link already filled in.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VideoActionSheet(
    item: FeedItem,
    isSaved: Boolean,
    savedCount: Int,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSaved: () -> Unit,
    onToggleSave: () -> Unit,
) {
    val context = LocalContext.current
    val source = sourceFromName(item.source)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = item.title.ifBlank { item.pageUrl },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = listOf(item.creator, source.badge)
                        .filter { it.isNotBlank() }
                        .joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                StatsLine(
                    viewCount = item.viewCount,
                    likeCount = item.likeCount,
                    publishedAt = item.publishedAt,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            ActionRow(
                title = "Share",
                subtitle = "Send this link to another app",
                leading = { Icon(Icons.Default.Share, contentDescription = null) },
            ) {
                shareLink(context, item.pageUrl)
                onDismiss()
            }
            ActionRow(
                title = "Copy link",
                subtitle = "Copy it to the clipboard",
                leading = { CopyLinkGlyph() },
            ) {
                if (!copyLink(context, item.pageUrl)) {
                    toast(context, "Couldn't copy link")
                }
                onDismiss()
            }
            ActionRow(
                title = if (isSaved) "Remove from saved" else "Save",
                subtitle = if (isSaved) {
                    "Stored on this device"
                } else {
                    "Keep this link on this device"
                },
                leading = { Icon(Icons.Default.Star, contentDescription = null) },
            ) {
                onToggleSave()
            }
            ActionRow(
                title = "Download",
                subtitle = "Open in a web downloader",
                leading = { DownloadGlyph() },
            ) {
                openDownloader(context, item)
                onDismiss()
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            ActionRow(
                title = "Settings",
                subtitle = "Storage folder, backup and reset",
                leading = { Icon(Icons.Default.Settings, contentDescription = null) },
            ) {
                onOpenSettings()
            }
            ActionRow(
                title = "Show saved",
                subtitle = if (savedCount > 0) {
                    "$savedCount saved on this device"
                } else {
                    "Videos you saved appear here"
                },
                leading = { SavedBookmarkBadge(count = savedCount) },
            ) {
                onOpenSaved()
            }
        }
    }
}

@Composable
private fun ActionRow(
    title: String,
    subtitle: String,
    leading: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        leadingContent = leading,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}

/** Minimal copy glyph (material-icons-core has no ContentCopy). */
@Composable
private fun CopyLinkGlyph(modifier: Modifier = Modifier) {
    val color = LocalContentColor.current
    Canvas(modifier = modifier.size(24.dp)) {
        val stroke = 1.8.dp.toPx()
        val corner = CornerRadius(2.5.dp.toPx())
        val width = 12.dp.toPx()
        val height = 14.dp.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset(8.dp.toPx(), 3.dp.toPx()),
            size = Size(width, height),
            cornerRadius = corner,
            style = Stroke(stroke),
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(4.dp.toPx(), 7.dp.toPx()),
            size = Size(width, height),
            cornerRadius = corner,
            style = Stroke(stroke),
        )
    }
}

/** Minimal download glyph (arrow into a tray). */
@Composable
private fun DownloadGlyph(modifier: Modifier = Modifier) {
    val color = LocalContentColor.current
    Canvas(modifier = modifier.size(24.dp)) {
        val stroke = 2.dp.toPx()
        val centerX = size.width / 2f
        val tipY = 15.dp.toPx()
        drawLine(
            color = color,
            start = Offset(centerX, 3.dp.toPx()),
            end = Offset(centerX, tipY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(centerX - 4.dp.toPx(), tipY - 4.dp.toPx()),
            end = Offset(centerX, tipY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(centerX + 4.dp.toPx(), tipY - 4.dp.toPx()),
            end = Offset(centerX, tipY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(4.dp.toPx(), 19.dp.toPx()),
            end = Offset(size.width - 4.dp.toPx(), 19.dp.toPx()),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

private fun shareLink(context: Context, url: String) {
    try {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }
        context.startActivity(Intent.createChooser(send, "Share video"))
    } catch (error: Exception) {
        Log.w(FEED_TAG, "Share failed for $url", error)
        toast(context, "Couldn't share this link")
    }
}

private fun copyLink(context: Context, url: String, showConfirmation: Boolean = true): Boolean {
    return try {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("Video link", url))
        // Android 13+ shows its own clipboard confirmation; avoid a double toast.
        if (showConfirmation && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            toast(context, "Link copied")
        }
        true
    } catch (error: Exception) {
        Log.w(FEED_TAG, "Copy failed for $url", error)
        false
    }
}

private fun openDownloader(context: Context, item: FeedItem) {
    val downloaderUrl = DownloaderPolicy.downloaderUrl(item.pageUrl, item.source)
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(downloaderUrl)))
    } catch (error: Exception) {
        Log.w(FEED_TAG, "No browser for downloader $downloaderUrl", error)
        copyLink(context, item.pageUrl, showConfirmation = false)
        toast(context, "Couldn't open downloader; link copied")
    }
}

private fun toast(context: Context, message: String) {
    try {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {
        // Toast can fail on a torn-down activity; never crash an action for it.
    }
}

