package com.example.feeder.discovery

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.example.feeder.repository.FeedRepository
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

/**
 * Weights for each platform in the discovery pool. These add up to ~100%:
 *   YouTube ~38%, Reddit ~22%, X ~20%, Instagram ~12%, TikTok ~8%.
 *
 * The worker fetches roughly these proportions each discovery cycle so no
 * single platform dominates the pool or is polled aggressively.
 */
object SourceWeights {
    const val YOUTUBE = 38
    const val REDDIT = 22
    const val X = 20
    const val INSTAGRAM = 12
    const val TIKTOK = 8

    val all = mapOf(
        "YOUTUBE" to YOUTUBE,
        "REDDIT" to REDDIT,
        "X" to X,
        "INSTAGRAM" to INSTAGRAM,
        "TIKTOK" to TIKTOK,
    )
}

/**
 * Rolling discovery buffer targets (unbounded feed, not a fixed 100-video cap).
 * The UI asks for a refill below LOW_WATER_MARK; each run adds up to
 * BATCH_SIZE, capped at HIGH_WATER_MARK buffered unplayed rows.
 */
object PoolTargets {
    const val LOW_WATER_MARK = DiscoveryPolicy.LOW_WATER_MARK
    const val HIGH_WATER_MARK = DiscoveryPolicy.HIGH_WATER_MARK
    const val BATCH_SIZE = DiscoveryPolicy.BATCH_SIZE
}

/** TikTok cooldown: at most MAX_PER_BATCH links every ~3 hours. */
object TikTokCooldown {
    /** Minimum ms between TikTok discovery batches (~3 hours). */
    const val MIN_INTERVAL_MS = 3L * 60L * 60L * 1000L
    const val MAX_PER_BATCH = 6
}

/**
 * Tracks when each platform was last polled, enforcing strict per-platform
 * cooldowns so no platform is hit aggressively — especially TikTok, where
 * too-frequent calls produce source/API errors.
 *
 * Timestamps are persisted to SharedPreferences so a process restart does
 * NOT reset them: resetting would be the unsafe direction for TikTok (the
 * 3h guardrail would restart on every app launch and hammer the source).
 */
class PlatformCooldowns(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Current endpoints for a platform, including persisted health. */
    fun endpoints(source: String): List<EndpointBudgetPolicy.Endpoint> =
        EndpointBudgetPolicy.DEFAULT_POOLS[source].orEmpty().map { base ->
            val k = key(source, base.id)
            base.copy(
                lastUsedAt = prefs.getLong("last_$k", 0L),
                cooldownMs = prefs.getLong("cool_$k", base.cooldownMs),
                consecutiveFailures = prefs.getInt("fail_$k", 0),
                disabled = prefs.getBoolean("off_$k", false),
            )
        }

    /** Least-recently-used ready endpoint, or the soonest wait. */
    fun choose(source: String): EndpointBudgetPolicy.Decision =
        EndpointBudgetPolicy.choose(source, endpoints(source), System.currentTimeMillis())

    fun hasReadyEndpoint(source: String): Boolean = choose(source).endpoint != null

    /** Records one endpoint use; failures grow only that endpoint's backoff. */
    fun record(source: String, endpointId: String, success: Boolean) {
        val current = endpoints(source).firstOrNull { it.id == endpointId } ?: return
        // Discovery failures are treated as transient (throttles, archive
        // timeouts): the endpoint backs off up to 1 h but is never disabled
        // for the process lifetime, so a cooled-down X/Brave/Arctic Shift
        // comes back by itself.
        recordStandalone(current, success, transient = true)
    }

    /**
     * A standalone persisted budget outside the platform pools - the feed's
     * embed player is effectively an endpoint too (it can succeed, throttle
     * with 2005 or fail hard), so it gets the same exponential backoff and
     * success-decay instead of a hardcoded retry.
     */
    fun standaloneEndpoint(
        source: String,
        id: String,
        baseCooldownMs: Long,
    ): EndpointBudgetPolicy.Endpoint {
        val k = key(source, id)
        return EndpointBudgetPolicy.Endpoint(id, source, baseCooldownMs).copy(
            lastUsedAt = prefs.getLong("last_$k", 0L),
            cooldownMs = prefs.getLong("cool_$k", baseCooldownMs),
            consecutiveFailures = prefs.getInt("fail_$k", 0),
            disabled = prefs.getBoolean("off_$k", false),
        )
    }

    /** Records one use of a standalone endpoint with the same persistence. */
    fun recordStandalone(
        endpoint: EndpointBudgetPolicy.Endpoint,
        success: Boolean,
        transient: Boolean = false,
    ) {
        val updated = EndpointBudgetPolicy.record(
            endpoint,
            success,
            System.currentTimeMillis(),
            transient,
        )
        val k = key(updated.source, updated.id)
        prefs.edit()
            .putLong("last_$k", updated.lastUsedAt)
            .putLong("cool_$k", updated.cooldownMs)
            .putInt("fail_$k", updated.consecutiveFailures)
            .putBoolean("off_$k", updated.disabled)
            .apply()
    }

    private fun key(source: String, endpointId: String) = "${source}_$endpointId"

    companion object {
        private const val PREFS_NAME = "discovery_cooldowns"
    }
}

/**
 * Result of a discovery cycle: how many candidates were added per platform.
 */
data class DiscoveryResult(
    val youtube: Int = 0,
    val reddit: Int = 0,
    val x: Int = 0,
    val instagram: Int = 0,
    val tiktok: Int = 0,
) {
    val total: Int get() = youtube + reddit + x + instagram + tiktok
}

/**
 * WorkManager worker that runs in the background to maintain a rolling local
 * pool of unplayed candidates (low-water 120 / high-water 500, batch <= 120).
 *
 * Uses weighted source allocation with strict per-platform cooldowns so no
 * platform is polled aggressively. Platform-specific fetching delegates to
 * PlatformFetchers; each fetcher returns clean page URLs + metadata which are
 * atomically appended to storage as FeedItem rows with fresh ids.
 */
class DiscoveryWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val storage = FeedStorage.getInstance(
        context.applicationContext,
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO),
    )
    private val cooldowns = PlatformCooldowns(context)
    /** Per-URL detected language cache for this run (never persisted). */
    private val languageCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    override suspend fun doWork(): Result {
        // Hard guard against concurrent discovery runs (e.g. app-start
        // one-off racing a UI-triggered one-off): without this, two workers
        // could both pass the TikTok cooldown check before either marks it.
        if (!RUNNING.compareAndSet(false, true)) {
            return Result.success(
                Data.Builder().putInt("candidates_added", 0).putString("skipped", "already running").build(),
            )
        }
        return try {
            withContext(Dispatchers.IO) {
                discover()
            }
        } finally {
            RUNNING.set(false)
        }
    }

    private suspend fun discover(): Result {
        try {
            // Phase 2.8: apply retention, fold journals and archive eats even
            // when the UI never opened (background-only days).
            try {
                storage.runMaintenance()
            } catch (error: Exception) {
                android.util.Log.w(WORKER_TAG, "Storage maintenance failed", error)
            }
            val unplayed = storage.countUnplayed()
            val needed = DiscoveryPolicy.batchSizeFor(unplayed)
            if (needed <= 0) {
                return Result.success(
                    Data.Builder()
                        .putInt("candidates_added", 0)
                        .putString("skipped", "buffer full above high-water mark")
                        .build(),
                )
            }

            // Allocate this run's batch slots across platforms by weight.
            val allocation = allocateSlots(needed)
            // Phase 3.0d: one immutable snapshot of explicit preferences for
            // this run. Empty on first run, so discovery stays fully random.
            val taste = loadTaste()
            // C1: route the weighted query mix to the platforms. Each adapter
            // receives only its own queries.
            val routedQueries = try {
                routedQueries()
            } catch (error: Exception) {
                android.util.Log.w(WORKER_TAG, "Query routing unavailable; using taste", error)
                emptyMap()
            }
            // AI-only query engine: with no menu items and no AI seeds yet
            // (fresh install before the model's first generation finishes),
            // there is nothing worth searching - junk queries are how the
            // pool filled with kids/foreign-language content. Wait for the
            // model instead; X has no non-query surface at all.
            val hasQueries = routedQueries.values.any { it.isNotEmpty() }
            if (!hasQueries && taste.isEmpty) {
                android.util.Log.i(
                    WORKER_TAG,
                    "no queries yet (no menu, AI seeds pending); skipping run",
                )
                return Result.success(
                    Data.Builder()
                        .putInt("candidates_added", 0)
                        .putString("skipped", "waiting for AI seed queries")
                        .build(),
                )
            }
            android.util.Log.i(
                WORKER_TAG,
                "discovery run: unplayed=$unplayed batch=$needed allocation=$allocation " +
                    "taste[${taste.summary()}]",
            )
            // Fetch every platform concurrently (network I/O overlaps) and
            // insert each complete batch atomically. Weights still determine
            // how many candidates each source contributes per run.
            val result = kotlinx.coroutines.coroutineScope {
                val yt = async {
                    fetchPlatform(
                        "YOUTUBE",
                        allocation["YOUTUBE"] ?: 0,
                        taste,
                        routedQueries["YOUTUBE"].orEmpty(),
                    )
                }
                val reddit = async {
                    fetchPlatform(
                        "REDDIT",
                        allocation["REDDIT"] ?: 0,
                        taste,
                        routedQueries["REDDIT"].orEmpty(),
                    )
                }
                val x = async {
                    fetchPlatform("X", allocation["X"] ?: 0, taste, routedQueries["X"].orEmpty())
                }
                val ig = async {
                    fetchPlatform(
                        "INSTAGRAM",
                        allocation["INSTAGRAM"] ?: 0,
                        taste,
                        routedQueries["INSTAGRAM"].orEmpty(),
                    )
                }
                val tt = async {
                    fetchPlatform(
                        "TIKTOK",
                        allocation["TIKTOK"] ?: 0,
                        taste,
                        routedQueries["TIKTOK"].orEmpty(),
                    )
                }
                DiscoveryResult(
                    youtube = yt.await(),
                    reddit = reddit.await(),
                    x = x.await(),
                    instagram = ig.await(),
                    tiktok = tt.await(),
                )
            }

            return Result.success(
                Data.Builder().putInt("candidates_added", result.total).build(),
            )
        } catch (e: Exception) {
            return Result.failure(
                Data.Builder().putString("error", e.message ?: "discovery failed").build(),
            )
        }
    }

    /**
     * Allocates [totalNeeded] slots across platforms proportional to their
     * weights, rounded to integers. Remainder goes to the highest-weight
     * platforms first.
     */
    /**
     * The user's per-platform weights (Menu -> Sources), defaulting to equal.
     * Read from user_settings.json so a slider change applies to the next run.
     */
    private suspend fun userWeights(): Map<String, Double> = try {
        SourceWeightPolicy.sanitize(storage.loadAppSettings().sourceWeights)
    } catch (error: Exception) {
        SourceWeightPolicy.EQUAL
    }

    private suspend fun allocateSlots(totalNeeded: Int): Map<String, Int> {
        val weights = SourceWeightPolicy.toIntWeights(userWeights())
        // Equal weights only mean equal shares if the allocation chases the
        // pool's actual deficit - otherwise the platforms that always deliver
        // keep winning and a failing one can never catch up.
        val current = try {
            storage.loadUnplayedCandidates()
                .groupingBy { it.source.uppercase() }
                .eachCount()
        } catch (error: Exception) {
            android.util.Log.w(WORKER_TAG, "Pool counts unavailable; allocating by weight", error)
            emptyMap()
        }
        return DiscoveryPolicy.allocateByDeficit(totalNeeded, weights, current)
    }

    /**
     * Reads the explicit preference snapshot for this run: menu, user image
     * and eat log. Never throws - discovery must keep working with an empty
     * (fully random) taste.
     */
    /** The weighted query mix routed to each platform (C1). */
    private suspend fun routedQueries(): Map<String, List<String>> {
        val menu = storage.loadUserProfile()
        val image = storage.loadUserImage()
        val mix = QueryMixPolicy.mix(
            menu = menu.menuItems.map {
                QueryMixPolicy.MenuSeed(it.topic, it.weight, it.category)
            },
            comfort = menu.comfortMix,
            formatMix = menu.formatMix,
            blacklist = image.suppressed.map { it.label },
            aiSeeds = storage.loadInterests().map { it.topic },
        )
        return SourceQueryRouter.route(
            mix.queries,
            SourceWeightPolicy.sanitize(storage.loadAppSettings().sourceWeights),
        ).routes.also { routes ->
            android.util.Log.d(
                WORKER_TAG,
                "routed queries: mix=${mix.queries.size} " +
                    routes.mapValues { it.value.size },
            )
        }
    }

    private suspend fun loadTaste(): DiscoveryTaste = try {
        DiscoveryTaste.from(
            profile = storage.loadUserProfile(),
            image = storage.loadUserImage(),
            eats = storage.loadEatEvents(),
            aiQueries = storage.loadInterests().map { it.topic },
        )
    } catch (error: Exception) {
        android.util.Log.w(WORKER_TAG, "Taste profile unavailable; discovery stays random", error)
        DiscoveryTaste.EMPTY
    }

    /**
     * The user's language filter (empty = all languages). Read fresh each run
     * so a Languages-tab edit applies to the next discovery insert.
     */
    private suspend fun languageFilter(): List<String> = try {
        storage.loadAppSettings().allowedLanguages
    } catch (error: Exception) {
        android.util.Log.w(WORKER_TAG, "Language filter unavailable; inserting all", error)
        emptyList()
    }

    /**
     * Fetches up to [limit] candidates for [source], respecting cooldowns.
     * Returns the number actually inserted into storage.
     */
    private suspend fun fetchPlatform(
        source: String,
        limit: Int,
        taste: DiscoveryTaste,
        queries: List<String> = emptyList(),
    ): Int {
        if (limit <= 0) return 0
        // 3.5j: budget per ENDPOINT. Many endpoints = more capacity, each
        // still politely throttled.
        val decision = cooldowns.choose(source)
        val endpoint = decision.endpoint
        if (endpoint == null) {
            android.util.Log.i(WORKER_TAG, "$source skipped (${decision.reason})")
            return 0
        }
        android.util.Log.d(WORKER_TAG, "$source endpoint=${endpoint.id}")

        val candidates: List<FeedItem> = if (source == "X") {
            fetchXWithBudget(limit, taste, queries, endpoint.id)
        } else {
            val fetched = when (source) {
                "YOUTUBE" -> PlatformFetchers.fetchYouTube(limit, taste, queries)
                "REDDIT" -> PlatformFetchers.fetchReddit(limit, taste, queries)
                "INSTAGRAM" -> PlatformFetchers.fetchInstagram(limit, taste, queries)
                "TIKTOK" -> fetchTikTokCandidates(limit, taste, queries, endpoint.id)
                else -> emptyList()
            }
            cooldowns.record(source, endpoint.id, success = fetched.isNotEmpty())
            fetched
        }
        if (candidates.isEmpty()) return 0
        // Language filter at INSERT time (the pick-time filter alone could not
        // keep the pool clean): drop candidates whose detected language is not
        // allowed BEFORE they ever reach storage. Unknown-language content
        // always passes (a filter must not hide items it could not classify),
        // so a filtered feed stays full while confidently foreign rows never
        // fill the pool. Only the language IN the video/title matters, never
        // the region it was uploaded from.
        val allowed = languageFilter()
        val toInsert: List<FeedItem> = if (allowed.isEmpty()) {
            candidates
        } else {
            val kept = ArrayList<FeedItem>()
            var dropped = 0
            for (item in candidates) {
                val detected = languageCache.getOrPut(item.pageUrl) {
                    com.example.feeder.language.LanguageDetector.detect(
                        listOfNotNull(item.title, item.creator, item.description)
                            .joinToString(" "),
                    )
                }
                if (com.example.feeder.language.LanguagePolicy.allows(detected, allowed)) {
                    kept += item
                } else {
                    dropped++
                }
            }
            if (dropped > 0) {
                android.util.Log.i(
                    WORKER_TAG,
                    "$source language-filtered $dropped of ${candidates.size} candidates",
                )
            }
            kept
        }
        if (toInsert.isEmpty()) return 0

        // Atomically assigns ids + appends to the existing pool — never
        // replaces it, and safe if platforms are fetched concurrently.
        val inserted = storage.appendWithNewIds(toInsert)
        android.util.Log.i(WORKER_TAG, "$source inserted $inserted candidates (fetched ${candidates.size})")
        return inserted
    }

    /**
     * X uses several search surfaces in one run (chosen primary first, then
     * other ready surfaces) and a separate FxTwitter resolver budget. Every
     * endpoint that actually answered is recorded against its own health;
     * one surface's success never clears another's failure backoff.
     */
    private suspend fun fetchXWithBudget(
        limit: Int,
        taste: DiscoveryTaste,
        queries: List<String>,
        primaryEndpoint: String,
    ): List<FeedItem> {
        val now = System.currentTimeMillis()
        val resolver = cooldowns.standaloneEndpoint(
            "X",
            EndpointBudgetPolicy.X_RESOLVER,
            EndpointBudgetPolicy.COOLDOWN_SEARCH,
        )
        if (resolver.disabled || now - resolver.lastUsedAt < resolver.cooldownMs) {
            android.util.Log.i(WORKER_TAG, "X skipped (fxtwitter cooling down)")
            return emptyList()
        }
        val ready = cooldowns.endpoints("X")
            .filter { !it.disabled && now - it.lastUsedAt >= it.cooldownMs }
            .map { it.id }
            .toSet()
        val outcome = PlatformFetchers.fetchX(
            limit = limit,
            taste = taste,
            queries = queries,
            primaryEndpoint = primaryEndpoint,
            readyEndpoints = ready,
        )
        for ((endpointId, success) in outcome.endpointOutcomes) {
            cooldowns.record("X", endpointId, success)
        }
        outcome.resolverSuccess?.let { success ->
            cooldowns.recordStandalone(resolver, success, transient = true)
        }
        return outcome.items
    }

    /**
     * C5: TikTok discovery plus snowball bookkeeping. Creators are NEVER
     * picked from a profile list or a menu word: the graph only records
     * handles from videos that AI/menu-driven content search actually
     * surfaced, and a poll rotates through them least-recently-polled so no
     * profile or clip dominates. The graph is derived data (never watchtime,
     * completion or skips).
     */
    private suspend fun fetchTikTokCandidates(
        limit: Int,
        taste: DiscoveryTaste,
        queries: List<String>,
        endpointId: String,
    ): List<FeedItem> {
        val graph = try {
            storage.loadTikTokGraph()
        } catch (error: Exception) {
            android.util.Log.w(WORKER_TAG, "TikTok graph unavailable", error)
            TikTokSnowballPolicy.Graph()
        }
        // Rotation order: most hits first, then least recently polled.
        val creators = TikTokSnowballPolicy.nextCreators(graph, 2).map { it.handle }
        val embedSlot = endpointId.startsWith("tiktok-embed")
        val waybackSlot = endpointId.startsWith("tiktok-wayback")
        val candidates: List<FeedItem>
        val polledOk: List<String>
        when {
            embedSlot && creators.isNotEmpty() -> {
                val result = PlatformFetchers.fetchTikTokCreatorEmbed(creators, limit)
                candidates = result.items
                polledOk = result.polled
            }
            waybackSlot && creators.isNotEmpty() -> {
                // Historical backfill is not freshness: it never counts as a
                // creator poll and never moves the creator's health. One
                // creator per run keeps the slow CDX queries bounded.
                candidates = PlatformFetchers.fetchTikTokWayback(creators.take(1), limit)
                polledOk = emptyList()
            }
            else -> {
                // Also the empty-graph case for embed/wayback slots: run the
                // AI/menu query mix through search so the graph is seeded from
                // real content, never from an official profile of a menu word.
                candidates = PlatformFetchers.fetchTikTok(limit, taste, queries)
                polledOk = emptyList()
            }
        }
        try {
            // Only real TikTok items contribute handles/tags (a Reddit-mirror
            // row is tagged TIKTOK but carries a Reddit title and URL).
            val tiktokItems = candidates.filter {
                TikTokSnowballPolicy.creatorOf(it.pageUrl) != null
            }
            val handles = tiktokItems.mapNotNull { TikTokSnowballPolicy.creatorOf(it.pageUrl) }
            val tags = tiktokItems.flatMap { TikTokSnowballPolicy.tagsIn(it.title) }
            // An embed poll returns the creator's own known videos: counting
            // them as hits would keep that creator permanently at the top of
            // the queue. New handles only for embed results.
            var updated = TikTokSnowballPolicy.merge(
                graph,
                handles,
                tags,
                countExisting = !embedSlot,
            )
            val now = System.currentTimeMillis()
            for (handle in polledOk) {
                updated = TikTokSnowballPolicy.recordPoll(
                    updated,
                    handle,
                    now,
                    foundVideos = candidates.count {
                        TikTokSnowballPolicy.creatorOf(it.pageUrl) == handle
                    },
                )
            }
            if (updated != graph) {
                storage.saveTikTokGraph(updated)
                android.util.Log.i(
                    WORKER_TAG,
                    "TikTok graph: ${updated.creators.size} creators, ${updated.tags.size} tags" +
                        if (polledOk.isEmpty()) "" else ", polled=${polledOk.joinToString(",")}",
                )
            }
        } catch (error: Exception) {
            android.util.Log.w(WORKER_TAG, "TikTok graph update failed", error)
        }
        return candidates
    }

    companion object {
        const val WORKER_TAG = "DiscoveryWorker"
        private val RUNNING = java.util.concurrent.atomic.AtomicBoolean(false)
        private const val ONE_OFF_NAME = "discovery_one_off"
        private const val PERIODIC_NAME = "discovery_periodic"
        private val NETWORK_CONSTRAINTS = androidx.work.Constraints.Builder()
            .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()

        /**
         * True when at least one platform's cooldown has elapsed. The UI uses
         * this before enqueueing an on-demand refill so a drained pool does
         * not churn WorkManager every few seconds while every source is still
         * cooling down.
         */
        fun hasReadySource(context: Context): Boolean {
            val cooldowns = PlatformCooldowns(context)
            val now = System.currentTimeMillis()
            return SourceWeights.all.keys.any { source ->
                val searchReady = cooldowns.endpoints(source).any {
                    !it.disabled && now - it.lastUsedAt >= it.cooldownMs
                }
                if (source != "X") {
                    searchReady
                } else {
                    val resolver = cooldowns.standaloneEndpoint(
                        "X",
                        EndpointBudgetPolicy.X_RESOLVER,
                        EndpointBudgetPolicy.COOLDOWN_SEARCH,
                    )
                    searchReady && !resolver.disabled &&
                        now - resolver.lastUsedAt >= resolver.cooldownMs
                }
            }
        }

        /**
         * Enqueue a one-off discovery run. Deduplicated by name so the UI can
         * call this freely (e.g. when the user nears the end of the feed)
         * without stacking duplicate workers.
         */
        fun enqueue(context: Context) {
            androidx.work.WorkManager.getInstance(context)
                .enqueueUniqueWork(
                    ONE_OFF_NAME,
                    androidx.work.ExistingWorkPolicy.KEEP,
                    androidx.work.OneTimeWorkRequestBuilder<DiscoveryWorker>()
                        .setConstraints(NETWORK_CONSTRAINTS)
                        .addTag(WORKER_TAG)
                        .build(),
                )
        }

        /**
         * Enqueue the periodic background discovery (every 30 min, network +
         * battery-aware) that keeps the rolling candidate pool topped up.
         */
        fun enqueuePeriodic(context: Context) {
            androidx.work.WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(
                    PERIODIC_NAME,
                    androidx.work.ExistingPeriodicWorkPolicy.KEEP,
                    androidx.work.PeriodicWorkRequestBuilder<DiscoveryWorker>(
                        30,
                        java.util.concurrent.TimeUnit.MINUTES,
                    )
                        .setConstraints(NETWORK_CONSTRAINTS)
                        .addTag(WORKER_TAG)
                        .build(),
                )
        }
    }
}
