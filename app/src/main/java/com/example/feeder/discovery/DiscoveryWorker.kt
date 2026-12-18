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
        val updated = EndpointBudgetPolicy.record(current, success, System.currentTimeMillis())
        val k = key(source, endpointId)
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
                val ig = async { fetchPlatform("INSTAGRAM", allocation["INSTAGRAM"] ?: 0, taste) }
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

    private suspend fun allocateSlots(totalNeeded: Int): Map<String, Int> =
        DiscoveryPolicy.allocateSlots(
            totalNeeded,
            SourceWeightPolicy.toIntWeights(userWeights()),
        )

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
        ).routes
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

        val candidates = when (source) {
            "YOUTUBE" -> PlatformFetchers.fetchYouTube(limit, taste, queries)
            "REDDIT" -> PlatformFetchers.fetchReddit(limit, taste, queries)
            "X" -> PlatformFetchers.fetchX(limit, taste, queries)
            "INSTAGRAM" -> PlatformFetchers.fetchInstagram(limit, taste)
            "TIKTOK" -> PlatformFetchers.fetchTikTok(limit, taste, queries)
            else -> emptyList()
        }

        cooldowns.record(source, endpoint.id, success = candidates.isNotEmpty())
        if (candidates.isEmpty()) return 0

        // Atomically assigns ids + appends to the existing pool — never
        // replaces it, and safe if platforms are fetched concurrently.
        val inserted = storage.appendWithNewIds(candidates)
        android.util.Log.i(WORKER_TAG, "$source inserted $inserted candidates (fetched ${candidates.size})")
        return inserted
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
            return SourceWeights.all.keys.any { cooldowns.hasReadyEndpoint(it) }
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
