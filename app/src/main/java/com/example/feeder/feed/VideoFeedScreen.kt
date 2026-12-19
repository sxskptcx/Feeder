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
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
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
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableIntStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlin.random.Random
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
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
import com.example.feeder.discovery.DiscoveryWorker
import com.example.feeder.discovery.PoolTargets
import com.example.feeder.menu.MenuScreen
import com.example.feeder.preference.CurationBreakdown
import com.example.feeder.preference.CurationContext
import com.example.feeder.preference.CurationPolicy
import com.example.feeder.preference.PreferenceEngine
import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.SourceWeightPolicy
import com.example.feeder.language.LanguageDetector
import com.example.feeder.language.LanguagePolicy
import com.example.feeder.repository.FeedRepository
import com.example.feeder.settings.CookReviewSheet
import com.example.feeder.settings.SettingsSheet
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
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

/** Number of validated, ready-to-play items kept ahead of the current page. */
private const val PREFETCH_AHEAD = 4

/**
 * How many candidates resolve in parallel to fill the prefetch window.
 * Resolution can take 3-12 s per candidate (Invidious/yt-dlp/Reddit), so a
 * serial pipeline leaves the pager with a single page after a cold start.
 */
private const val RESOLVE_CONCURRENCY = 3

/**
 * How many of the best curated candidates are queued for semantic embedding.
 * Bounded work: only what could be served next, never the whole pool.
 */
private const val SEMANTIC_WINDOW = 24

/** Minimum delay between WorkManager refill requests from the UI. */
private const val DISCOVERY_REQUEST_GATE_MS = 15_000L

private const val FEED_TAG = "FeederFeed"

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
            CookieHandler.setDefault(CookieManager(null, CookiePolicy.ACCEPT_ALL))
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

    // One-time: purge the Phase-2 placeholder interests so discovery only
    // ever searches model-generated or menu-derived queries.
    LaunchedEffect(Unit) {
        repository.retireLegacyInterestSeeds()
    }

    // Zero-error feed state:
    //  - feedItems contains ONLY candidates whose stream passed preflight
    //    resolution (so every visible pager page has a Ready stream).
    //  - resolvedStreams maps pageUrl -> validated stream.
    //  - failed candidates are quarantined in storage and never enter feedItems.
    var feedItems by remember { mutableStateOf<List<FeedItem>>(emptyList()) }
    val resolvedStreams = remember { mutableStateMapOf<String, ResolvedStream>() }
    // C5: TikTok pages whose direct stream failed, shown through the official
    // embed player instead (pageUrl -> numeric post id). Playback only.
    val embedPages = remember { mutableStateMapOf<String, String>() }
    // Debug-only force switch so the embed path is testable on a real phone.
    val forceEmbed = remember { FeedDebug.forceTikTokEmbed(context) }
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
    val rejectedUrls = remember { mutableSetOf<String>() }
    val eatenUrls = remember { mutableSetOf<String>() }
    // 3.2: user language filter (empty = all) + per-URL detection cache.
    var allowedLanguages by remember { mutableStateOf<List<String>>(emptyList()) }
    // 3.5f: platforms the user kept above 0% (all by default, one in strict mode).
    var activeSources by remember { mutableStateOf(SourceWeightPolicy.SOURCES.toSet()) }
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
    var poolStats by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    val discoveryGate = remember { AtomicLong(0L) }
    // rememberSaveable: folding/unfolding or rotating keeps the menu open.
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    // Phase 2.7: storage settings, opened from the long-press action sheet.
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    // Long-press action sheet target + links already saved on device.
    var actionItem by remember { mutableStateOf<FeedItem?>(null) }
    var savedUrls by remember { mutableStateOf<Set<String>>(emptySet()) }
    val openMenuThresholdPx = with(LocalDensity.current) { 72.dp.toPx() }

    // Phase 2.5c: preference engine, loaded lazily from the repository so the
    // UI never blocks waiting for it. Learns exclusively from explicit eat
    // signals — never watchtime or hidden engagement metrics.
    var preferenceEngine by remember {
        mutableStateOf<PreferenceEngine?>(null)
    }

    fun requestDiscoveryIfStale() {
        val now = System.currentTimeMillis()
        val last = discoveryGate.get()
        if (now - last < DISCOVERY_REQUEST_GATE_MS) return
        if (!discoveryGate.compareAndSet(last, now)) return
        // AI-only query engine: the model's seed queries are the only
        // randomness source. When they are missing (fresh install, or the
        // manifest was wiped), ask the model for a batch now - the next
        // worker run will build its mix from them instead of skipping.
        scope.launch {
            if (repository.discoveryQueries().isEmpty()) {
                cookService.maybeRefreshDiscoveryQueries()
            }
        }
        // Do not wake WorkManager while every platform is still cooling down;
        // the 4s pool loop will call again once a cooldown expires.
        if (!DiscoveryWorker.hasReadySource(context)) return
        DiscoveryWorker.enqueue(context)
    }

    val pagerState = rememberPagerState(pageCount = { feedItems.size.coerceAtLeast(1) })

    // First-run seeding + initial discovery, then continuous background refill.
    LaunchedEffect(Unit) {
        savedUrls = withContext(Dispatchers.IO) {
            // Phase 2.8: apply retention, fold journals and archive eats once
            // per start before the pool is read.
            repository.runStorageMaintenance()
            // Template seeds from early development are retired for good:
            // never seeded again, and any row still in the pool is hidden.
            repository.retireTestVideoSeeds()
            repository.savedPageUrls()
        }
        if (discoveryGate.compareAndSet(0L, System.currentTimeMillis())) {
            DiscoveryWorker.enqueue(context)
        }
        // Load the preference engine (learned from eat events) once it exists.
        scope.launch {
            val engine = repository.getPreferenceEngine()
            preferenceEngine = engine
        }
        // Phase 2.9b: fold any new eats into the bounded user image. Runs in
        // the background; failures are logged by the repository, never shown.
        // 3.1c: no automatic AI run - the user starts a cook explicitly.
        scope.launch {
            repository.updateUserImageIfNeeded()
        }
        // Phase 3.0b/3.0c: keep feed_embeddings.json in step with eats + menu,
        // then rebuild the in-memory interest index from it. No-op when the
        // embedding model is not installed or nothing changed.
        scope.launch {
            embeddingService.backfill()
            semanticMatcher.setInterests(repository.semanticInterests())
        }
    }

    // Phase 3.0c: drains the bounded candidate queue in the background. The
    // curation loop only reads the vector cache, so ONNX latency (or a missing
    // model) can never stall scrolling; a failed batch is re-queued with backoff.
    LaunchedEffect(Unit) {
        while (isActive) {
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

    // Menu edits happen behind the Menu/Settings sheets; refresh the interest
    // index when they close so the dials/topics apply without an app restart.
    // 3.5f: a Menu/Settings edit must act IMMEDIATELY. Keep the pages up to
    // the current one, drop the pre-resolved ones ahead (they were selected
    // under the old menu/languages/sources), then reload the filters so the
    // next swipe reflects the edit.
    LaunchedEffect(menuOpen, settingsOpen) {
        if (!menuOpen && !settingsOpen) {
            semanticMatcher.setInterests(repository.semanticInterests())
            allowedLanguages = repository.languageFilter()
            activeSources = SourceWeightPolicy.activeSources(repository.sourceWeights())
            val keep = (pagerState.currentPage + 1).coerceAtLeast(1)
            if (feedItems.size > keep) {
                val dropped = feedItems.drop(keep)
                feedItems = feedItems.take(keep)
                dropped.forEach {
                    resolvedStreams.remove(it.pageUrl)
                    curationBreakdowns.remove(it.pageUrl)
                    attemptedUrls.remove(it.pageUrl)
                }
            }
        }
    }

    // Resolver pipeline: silently pre-resolve candidates ahead of the current
    // page. Successes append to feedItems (randomized source-balanced order);
    // failures are quarantined and skipped WITHOUT ever touching the UI.
    LaunchedEffect(Unit) {
        // Filters must be ready before the first pick, or the first pages
        // ignore strict source/language choices.
        allowedLanguages = repository.languageFilter()
        activeSources = SourceWeightPolicy.activeSources(repository.sourceWeights())
        while (isActive) {
            val targetSize = pagerState.currentPage + 1 + PREFETCH_AHEAD
            if (feedItems.size >= targetSize) {
                delay(250)
                continue
            }
            if (!isNetworkAvailable(context)) {
                delay(1_500)
                continue
            }
            val unplayed = withContext(Dispatchers.IO) {
                repository.loadUnplayedCandidates()
            }
            unplayedCount = unplayed.size
            poolStats = unplayed.groupingBy { it.source }.eachCount()

            // Phase 2.9e: composite, explainable curation.
            //   1. Filter out already-attempted, rejected, and eaten URLs.
            //   2. Score every candidate: menu topic match + hidden-gem boost
            //      + format fit (formatMix) + one exploration draw, weighted by
            //      comfortMix. Explicit signals only - never watchtime.
            //   3. Order by that score while keeping source diversity and
            //      format pacing (no more than 3 short clips in a row).
            // The breakdown travels with the page so the InfoPanel can explain
            // exactly why it was served.
            val remaining = unplayed.filter {
                it.pageUrl !in attemptedUrls &&
                    it.pageUrl !in rejectedUrls &&
                    it.pageUrl !in eatenUrls &&
                    it.source.uppercase() in activeSources &&
                    LanguagePolicy.allows(
                        languageFor(it),
                        allowedLanguages,
                    )
            }
            if (remaining.isEmpty()) {
                if (unplayedCount < PoolTargets.LOW_WATER_MARK) requestDiscoveryIfStale()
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
            val curated = CurationPolicy.curate(remaining, curationContext, Random)

            // Rotate the first batch away from a same-source session tail so
            // the next appended page never extends a run to three.
            // Visible feedItems are never reordered.
            val lastSource = feedItems.lastOrNull()?.source
            val lastTwoSame = feedItems.size >= 2 &&
                feedItems[feedItems.size - 1].source == feedItems[feedItems.size - 2].source
            val preferred = if (lastTwoSame && lastSource != null) {
                val firstDifferent = curated.indexOfFirst { it.item.source != lastSource }
                if (firstDifferent > 0) {
                    listOf(curated[firstDifferent]) +
                        curated.filterIndexed { index, _ -> index != firstDifferent }
                } else {
                    curated
                }
            } else {
                curated
            }
            // 3.0c: embed only the window that could be served next. The
            // matcher dedupes, caches per session and runs off this thread.
            preferred.take(SEMANTIC_WINDOW).forEach { semanticMatcher.enqueue(it.item) }
            val need = targetSize - feedItems.size
            val batch = preferred.take(need.coerceIn(1, RESOLVE_CONCURRENCY))
            if (batch.isEmpty()) {
                if (unplayedCount < PoolTargets.LOW_WATER_MARK) requestDiscoveryIfStale()
                delay(800)
                continue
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
            val sizeBeforeBatch = feedItems.size
            Log.d(
                FEED_TAG,
                "resolving ${batch.size} candidate(s) (window ${feedItems.size}/$targetSize, pool ${remaining.size})",
            )
            coroutineScope {
                batch.forEach { scored ->
                    val candidate = scored.item
                    launch(Dispatchers.IO) {
                        val stream: ResolvedStream? = try {
                            repository.resolveStreamFor(candidate)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Log.w(
                                FEED_TAG,
                                "Skipping unavailable candidate ${candidate.source} ${candidate.pageUrl}: ${error.message}",
                            )
                            null
                        }
                        if (stream == null) {
                            // C5: a TikTok page neither TikWM nor yt-dlp could
                            // resolve still plays through the official embed
                            // player. Playback only - never a preference signal.
                            val embedPostId = if (isNetworkAvailable(context)) {
                                TikTokEmbedPolicy.postId(candidate.pageUrl)
                            } else {
                                null
                            }
                            if (embedPostId != null && embedAllowed()) {
                                withContext(Dispatchers.Main.immediate) {
                                    embedPages[candidate.pageUrl] = embedPostId
                                    if (feedItems.none { it.pageUrl == candidate.pageUrl }) {
                                        feedItems = feedItems + candidate
                                    }
                                }
                                return@launch
                            }
                            if (isNetworkAvailable(context)) {
                                withContext(Dispatchers.Main.immediate) {
                                    rejectedUrls.add(candidate.pageUrl)
                                }
                                try {
                                    repository.rejectCandidate(candidate.id)
                                } catch (error: Exception) {
                                    Log.w(FEED_TAG, "Could not quarantine ${candidate.pageUrl}", error)
                                }
                            } else {
                                // Transient outage: retry later instead of poisoning the pool.
                                withContext(Dispatchers.Main.immediate) {
                                    attemptedUrls.remove(candidate.pageUrl)
                                }
                            }
                            return@launch
                        }
                        withContext(Dispatchers.Main.immediate) {
                            resolvedStreams[candidate.pageUrl] = stream
                            if (feedItems.none { it.pageUrl == candidate.pageUrl }) {
                                feedItems = feedItems + VideoMetadata.merge(candidate, stream)
                            }
                        }
                    }
                }
            }
            // Every candidate in the batch failed: pause briefly so an outage
            // cannot spin this loop (and the resolvers) at full speed.
            if (feedItems.size == sizeBeforeBatch) delay(800)
        }
    }

    // Rolling discovery refill + pool stats (4s cadence, never mutates order).
    LaunchedEffect(Unit) {
        var knownEatCount = -1
        while (isActive) {
            val unplayed = withContext(Dispatchers.IO) {
                repository.loadUnplayedCandidates()
            }
            unplayedCount = unplayed.size
            poolStats = unplayed.groupingBy { it.source }.eachCount()
            if (unplayedCount < PoolTargets.LOW_WATER_MARK) requestDiscoveryIfStale()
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

    // Feed the settled page's already-validated stream into the shared player.
    LaunchedEffect(settledPage, settledItem?.id, settledStream?.streamUrl, settledEmbed) {
        // A SurfaceView draws over other views: hide it on embed pages.
        feed.setSurfaceVisible(settledEmbed == null)
        if (settledItem != null && settledStream != null && settledEmbed == null) {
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
    suspend fun removePage(item: FeedItem) {
        rejectedUrls.add(item.pageUrl)
        resolvedStreams.remove(item.pageUrl)
        embedPages.remove(item.pageUrl)
        curationBreakdowns.remove(item.pageUrl)
        withContext(Dispatchers.IO) {
            try {
                repository.rejectCandidate(item.id)
            } catch (error: Exception) {
                Log.w(FEED_TAG, "Could not quarantine ${item.pageUrl}", error)
            }
        }
        val index = feedItems.indexOfFirst { it.pageUrl == item.pageUrl }
        if (index >= 0) {
            val updated = feedItems.toMutableList().also { it.removeAt(index) }
            feedItems = updated
            val target = index.coerceAtMost((updated.size - 1).coerceAtLeast(0))
            try {
                pagerState.scrollToPage(target)
            } catch (_: Exception) {
                // Pager may be leaving composition; next frame clamps itself.
            }
        }
    }

    // Runtime playback failure (e.g. CDN URL expired between preflight and
    // play): quarantine + silently remove the item and continue on the next
    // validated video. No error text is ever shown to the user.
    LaunchedEffect(feed.playbackError, settledPage, settledItem?.pageUrl) {
        val error = feed.playbackError ?: return@LaunchedEffect
        val item = settledItem ?: return@LaunchedEffect
        val stream = settledStream ?: return@LaunchedEffect
        if (!isNetworkAvailable(context)) {
            // Connectivity dropped mid-stream: wait and retry the same item
            // instead of quarantining a perfectly valid candidate.
            Log.w(FEED_TAG, "Offline during playback; will retry ${item.pageUrl}")
            while (isActive && !isNetworkAvailable(context)) delay(1_000)
            if (isActive) feed.replay(settledPage, stream)
            return@LaunchedEffect
        }
        Log.w(FEED_TAG, "Runtime playback error; skipping ${item.pageUrl}: $error")
        feed.stopAndClear()
        removePage(item)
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
    LaunchedEffect(settledPage, settledItem?.id) {
        val item = settledItem ?: return@LaunchedEffect
        if (!FeedMemoryPolicy.isCompacted(item)) return@LaunchedEffect
        if (resolvedStreams.containsKey(item.pageUrl)) return@LaunchedEffect
        val stream = withContext(Dispatchers.IO) {
            try {
                repository.resolveStreamFor(item)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(FEED_TAG, "Could not re-resolve pruned page ${item.pageUrl}", error)
                null
            }
        }
        if (stream != null) resolvedStreams[item.pageUrl] = stream
    }

    // WindowWidthSizeClass.Medium starts at 600dp: wide windows use the
    // 60/40 split; compact windows keep the full-screen player and overlay.
    val useSplitLayout = windowSizeClass.widthSizeClass != WindowWidthSizeClass.Compact
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            // Swipe right-to-left anywhere on the feed to slide the Menu in.
            // Vertical drags are left to the VerticalPager and horizontal
            // drags on the scrub bar are consumed by its Slider first.
            .pointerInput(menuOpen, openMenuThresholdPx) {
                if (menuOpen) return@pointerInput
                var totalDragX = 0f
                detectHorizontalDragGestures(
                    onDragStart = { totalDragX = 0f },
                    onHorizontalDrag = { _, dragAmount ->
                        totalDragX += dragAmount
                    },
                    onDragEnd = {
                        if (totalDragX <= -openMenuThresholdPx) {
                            menuOpen = true
                        }
                        totalDragX = 0f
                    },
                    onDragCancel = { totalDragX = 0f },
                )
            },
    ) {
        if (feedItems.isEmpty()) {
            // Loading-only empty state: never an error screen.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(color = Color.White)
                    Text(
                        text = "Finding available videos…",
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        } else if (!useSplitLayout) {
            FeedPager(
                feed = feed,
                pagerState = pagerState,
                items = feedItems,
                resolvedStreams = resolvedStreams,
                embedPostIds = embedPages,
                forceEmbed = forceEmbed,
                breakdowns = curationBreakdowns,
                repository = repository,
                showOverlay = true,
                unplayedCount = unplayedCount,
                poolStats = poolStats,
                eatenUrls = eatenUrls,
                onLongPress = { actionItem = it },
                onEaten = { cookService.onEatRecorded() },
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
                onEmbedFailed = { failed -> scope.launch { removePage(failed) } },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Row(modifier = Modifier.fillMaxSize()) {
                FeedPager(
                    feed = feed,
                    pagerState = pagerState,
                    items = feedItems,
                    resolvedStreams = resolvedStreams,
                    embedPostIds = embedPages,
                    forceEmbed = forceEmbed,
                    breakdowns = curationBreakdowns,
                    repository = repository,
                    showOverlay = false,
                    unplayedCount = unplayedCount,
                    poolStats = poolStats,
                    eatenUrls = eatenUrls,
                    onLongPress = { actionItem = it },
                    onEaten = { cookService.onEatRecorded() },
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
                    onEmbedFailed = { failed -> scope.launch { removePage(failed) } },
                    modifier = Modifier.weight(0.6f),
                )
                InfoPanel(
                    feed = feed,
                    pagerState = pagerState,
                    items = feedItems,
                    resolvedStreams = resolvedStreams,
                    breakdowns = curationBreakdowns,
                    unplayedCount = unplayedCount,
                    poolStats = poolStats,
                    onAction = { actionItem = it },
                    modifier = Modifier.weight(0.4f),
                )
            }
        }

        // Automatic cook: a non-blocking chip while it runs, then a short
        // apply/review card. Playback is never interrupted.
        if (cookStatus.running) {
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
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp),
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
        } else if (cookStatus.proposal != null &&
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
                        "Menu updated - applies automatically in a few seconds",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            onClick = {
                                cookService.reviewPending()
                                cookReviewOpen = true
                            },
                        ) { Text("Review") }
                        TextButton(
                            onClick = { cookService.discardProposal() },
                        ) { Text("Cancel") }
                        TextButton(
                            onClick = { cookService.applyPending() },
                        ) { Text("Apply now") }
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
                onClose = { menuOpen = false },
                onRefeed = {
                    scope.launch {
                        // Refeed regenerates the whole feed from the current
                        // menu/dials/AI seeds: unplayed rows are dropped, the
                        // discovery worker rebuilds its mix per run, and the
                        // model refreshes its seed batch. The AI seed store is
                        // never overwritten with menu queries.
                        val freed = repository.refeed()
                        DiscoveryWorker.enqueue(context)
                        cookService.maybeRefreshDiscoveryQueries(force = true)
                        menuOpen = false
                        Log.i(
                            "FeederFeed",
                            "Refeed freed $freed candidates",
                        )
                    }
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
                onDismiss = { actionItem = null },
                onOpenSettings = {
                    actionItem = null
                    settingsOpen = true
                },
                onToggleSave = {
                    val wasSaved = item.pageUrl in savedUrls
                    actionItem = null
                    scope.launch {
                        val updated = try {
                            withContext(Dispatchers.IO) {
                                if (wasSaved) {
                                    repository.removeSavedLink(item.pageUrl)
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

        currentPage = page
        currentPageUrl = stream.pageUrl
        expectedStreamUrl = streamUrl
        currentHeaders = headers
        playbackError = null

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
    resolvedStreams: Map<String, ResolvedStream>,
    embedPostIds: Map<String, String>,
    forceEmbed: Boolean,
    breakdowns: Map<String, CurationBreakdown>,
    repository: FeedRepository,
    showOverlay: Boolean,
    unplayedCount: Int,
    poolStats: Map<String, Int>,
    eatenUrls: MutableSet<String>,
    onLongPress: (FeedItem) -> Unit,
    onEaten: () -> Unit,
    onEmbedFailed: (FeedItem) -> Unit,
    onEmbedOutcome: (success: Boolean, transient: Boolean) -> Unit,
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
            // feedItems can shrink when a runtime playback error is quarantined;
            // the pager may still ask for the old index for one frame.
            val item = items.getOrNull(page) ?: return@VerticalPager
            VideoPage(
                item = item,
                stream = resolvedStreams[item.pageUrl],
                embedPostId = embedPostIds[item.pageUrl]
                    ?: if (forceEmbed && item.source == "TIKTOK") {
                        TikTokEmbedPolicy.postId(item.pageUrl)
                    } else {
                        null
                    },
                breakdown = breakdowns[item.pageUrl],
                isActive = page == pagerState.settledPage,
                feed = feed,
                repository = repository,
                showOverlay = showOverlay,
                unplayedCount = unplayedCount,
                poolStats = poolStats,
                eatenUrls = eatenUrls,
                onLongPress = onLongPress,
                onEaten = onEaten,
                onEmbedFailed = onEmbedFailed,
                onEmbedOutcome = onEmbedOutcome,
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
private fun PlayAffordance(modifier: Modifier = Modifier) {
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
    breakdown: CurationBreakdown?,
    isActive: Boolean,
    feed: FeedController,
    repository: FeedRepository,
    showOverlay: Boolean,
    unplayedCount: Int,
    poolStats: Map<String, Int>,
    eatenUrls: MutableSet<String>,
    onLongPress: (FeedItem) -> Unit,
    onEaten: () -> Unit,
    onEmbedFailed: (FeedItem) -> Unit,
    onEmbedOutcome: (success: Boolean, transient: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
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
            vibrator?.vibrate(40L)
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
                            if (currentIsActive) {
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
                },
        )

        if (embedPostId != null) {
            if (!embedReady) {
                CircularProgressIndicator(
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(36.dp),
                )
            } else if (!embedPlaying) {
                PlayAffordance(Modifier.align(Alignment.Center))
            }
        } else if (stream == null) {
            // Only shown transiently while the next validated item resolves.
            CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(36.dp),
            )
        } else {
            if (feed.isBuffering || feed.playbackError != null) {
                CircularProgressIndicator(
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(36.dp),
                )
            }
            // Errors are never rendered: FeedController reports them and the
            // screen silently quarantines + skips the item.
            if (!feed.isPlaying && !feed.isBuffering && feed.playbackError == null) {
                // Paused: play affordance in the center.
                PlayAffordance(Modifier.align(Alignment.Center))
            }
        }

        if (showOverlay) {
            SourceBadge(source, Modifier.align(Alignment.TopStart).padding(12.dp))

            // "Eaten" badge: shows once the user has double-tapped this video.
            if (isEaten) {
                Text(
                    text = "🍽️ Eaten",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(12.dp)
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = displayTitle,
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = { onLongPress(item) },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = "Video actions",
                                tint = Color.White,
                            )
                        }
                    }
                    StatsLine(
                        viewCount = displayViewCount,
                        likeCount = displayLikeCount,
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        text = "$displayCreator • ${formatDuration(displayDuration)}",
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    // The query that surfaced this video: the user asked to
                    // see WHY every video is in the feed. Always shown when
                    // known; never a preference signal.
                    if (item.discoveryQuery.isNotBlank()) {
                        Text(
                            text = "🔍 \"${item.discoveryQuery}\"",
                            color = Color.White.copy(alpha = 0.7f),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // Phase 2.9e: compact explanation, only when it says
                    // something (a first-run random pick needs no badge).
                    if (breakdown != null &&
                        (breakdown.topicMatch > 0.0 || breakdown.hiddenGem > 0.0)
                    ) {
                        Text(
                            text = breakdown.compactLine(),
                            color = Color.White.copy(alpha = 0.7f),
                            style = MaterialTheme.typography.labelSmall,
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
                } else {
                    Text(
                        text = item.pageUrl,
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (embedPostId != null) {
                    // No events means no duration: omit the scrub bar rather
                    // than show a dead control (embed/v2 has no protocol).
                    if (embedDurationMs > 0) {
                        SeekableScrubBar(
                            progress = embedPositionMs.toFloat() / embedDurationMs,
                            durationMs = embedDurationMs,
                            onSeek = { ms -> embedHandle.value?.send("seekTo", ms / 1000.0) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    SeekableScrubBar(
                        progress = progress,
                        durationMs = feed.player.duration,
                        onSeek = { feed.seekTo(it) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                // Discovery pool indicator (verification aid): how many
                // unplayed random candidates are loaded from the 5 platforms.
                Text(
                    text = poolLine(unplayedCount, poolStats),
                    color = Color.White.copy(alpha = 0.55f),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

/** Human-readable pool summary, e.g. "pool: 42 unplayed · YT 16 · REDDIT 9 · X 8 · IG 5 · TIKTOK 4". */
private fun poolLine(unplayedCount: Int, poolStats: Map<String, Int>): String {
    val order = listOf("YOUTUBE", "REDDIT", "X", "INSTAGRAM", "TIKTOK")
    val perSource = order.mapNotNull { s ->
        poolStats[s]?.let { "${s.take(2)} $it" }
    }
    return "pool: $unplayedCount unplayed" +
        (if (perSource.isNotEmpty()) " · " + perSource.joinToString(" · ") else "")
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
    resolvedStreams: Map<String, ResolvedStream>,
    breakdowns: Map<String, CurationBreakdown>,
    unplayedCount: Int,
    poolStats: Map<String, Int>,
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
            .padding(16.dp),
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
            )
        }

        if (stream == null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                Text("Loading video…", style = MaterialTheme.typography.titleMedium)
            }
        } else {
            Text(displayTitle, style = MaterialTheme.typography.titleMedium)
            StatsLine(
                viewCount = displayViewCount,
                likeCount = displayLikeCount,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
            Text(
                text = "by $displayCreator • ${formatDuration(displayDuration)}",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (item.discoveryQuery.isNotBlank()) {
                Text(
                    text = "Discovery query: \"${item.discoveryQuery}\"",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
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

        // Discovery pool status (verification aid): the infinite scroller is
        // fed by random background fetching from all 5 platforms.
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("Discovery pool", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = poolLine(unplayedCount, poolStats),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "Rolling infinite buffer: workers refill automatically below " +
                        "${PoolTargets.LOW_WATER_MARK} unplayed; unavailable videos are " +
                        "preflight-checked and skipped silently. TikTok is rate-protected " +
                        "(max 6 per 3h).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
    color: Color,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    val text = VideoMetadata.statsText(viewCount, likeCount)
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

    Column(modifier = modifier) {
        Text(
            text = cleaned,
            color = textColor,
            style = style,
            maxLines = if (expanded) Int.MAX_VALUE else collapsedMaxLines,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout ->
                if (!expanded) hasOverflow = layout.hasVisualOverflow
            },
        )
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
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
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

private fun formatDuration(totalSec: Int): String {
    if (totalSec <= 0) return "--:--"
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
