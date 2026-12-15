package com.example.feeder.discovery

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.example.feeder.repository.FeedRepository
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import kotlinx.coroutines.Dispatchers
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

/** Target pool size: keep 30 to 100 unplayed candidates in storage. */
object PoolTargets {
    const val MIN_UNPLAYED = 30
    const val MAX_UNPLAYED = 100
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
    private val memory = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Minimum ms between polls for each platform. */
    private fun minIntervalMs(source: String): Long = when (source) {
        "TIKTOK" -> TikTokCooldown.MIN_INTERVAL_MS
        "INSTAGRAM" -> 30L * 60L * 1000L // 30 min
        "X" -> 15L * 60L * 1000L // 15 min
        "REDDIT" -> 10L * 60L * 1000L // 10 min
        "YOUTUBE" -> 5L * 60L * 1000L // 5 min
        else -> 5L * 60L * 1000L
    }

    private fun lastPolled(source: String): Long {
        memory[source]?.let { return it }
        return prefs.getLong(key(source), 0L).also { memory[source] = it }
    }

    fun canPoll(source: String): Boolean =
        System.currentTimeMillis() - lastPolled(source) >= minIntervalMs(source)

    fun markPolled(source: String) {
        val now = System.currentTimeMillis()
        memory[source] = now
        prefs.edit().putLong(key(source), now).apply()
    }

    private fun key(source: String) = "last_polled_$source"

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
 * WorkManager worker that runs in the background to maintain a local pool of
 * 30-100 unplayed candidate video links in storage.
 *
 * Uses weighted source alternation with strict per-platform cooldowns so no
 * platform is polled aggressively. Platform-specific fetching delegates to
 * platform fetchers (stubbed below); each fetcher returns clean page URLs +
 * metadata which are inserted into storage as FeedItem rows.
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
            val unplayed = storage.countUnplayed()
            val needed = PoolTargets.MAX_UNPLAYED - unplayed
            if (needed <= 0) {
                return Result.success(Data.Builder().putInt("candidates_added", 0).build())
            }

            // Allocate the needed slots across platforms by weight.
            val allocation = allocateSlots(needed)
            val result = DiscoveryResult(
                youtube = fetchPlatform("YOUTUBE", allocation["YOUTUBE"] ?: 0),
                reddit = fetchPlatform("REDDIT", allocation["REDDIT"] ?: 0),
                x = fetchPlatform("X", allocation["X"] ?: 0),
                instagram = fetchPlatform("INSTAGRAM", allocation["INSTAGRAM"] ?: 0),
                tiktok = fetchPlatform("TIKTOK", allocation["TIKTOK"] ?: 0),
            )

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
    private fun allocateSlots(totalNeeded: Int): Map<String, Int> {
        val totalWeight = SourceWeights.all.values.sum()
        val raw = mutableMapOf<String, Int>()
        for ((source, weight) in SourceWeights.all) {
            raw[source] = (totalNeeded * weight / totalWeight).coerceAtLeast(0)
        }
        var allocated = raw.values.sum()
        val remainder = totalNeeded - allocated
        if (remainder > 0) {
            val sorted = SourceWeights.all.entries.sortedByDescending { it.value }
            for (index in 0 until remainder) {
                val (source, _) = sorted[index]
                val current = raw[source] ?: 0
                raw[source] = current + 1
            }
        }
        return raw
    }

    /**
     * Fetches up to [limit] candidates for [source], respecting cooldowns.
     * Returns the number actually inserted into storage.
     */
    private suspend fun fetchPlatform(source: String, limit: Int): Int {
        if (limit <= 0) return 0
        if (!cooldowns.canPoll(source)) {
            android.util.Log.i(WORKER_TAG, "$source skipped (cooldown active)")
            return 0
        }

        val candidates = when (source) {
            "YOUTUBE" -> PlatformFetchers.fetchYouTube(limit)
            "REDDIT" -> PlatformFetchers.fetchReddit(limit)
            "X" -> PlatformFetchers.fetchX(limit)
            "INSTAGRAM" -> PlatformFetchers.fetchInstagram(limit)
            "TIKTOK" -> PlatformFetchers.fetchTikTok(limit)
            else -> emptyList()
        }

        cooldowns.markPolled(source)
        if (candidates.isEmpty()) return 0

        // Assign stable storage ids (fetchers leave id = 0) and APPEND to the
        // existing pool — never replace it, otherwise previously discovered
        // candidates would be wiped on every cycle.
        val existing = storage.loadCandidates()
        var nextId = (existing.maxOfOrNull { it.id } ?: 0L) + 1
        val withIds = candidates.map { it.copy(id = nextId++) }
        storage.appendCandidates(withIds)
        android.util.Log.i(WORKER_TAG, "$source inserted ${withIds.size} candidates")
        return withIds.size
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
         * battery-aware) that keeps the local pool topped up at 30-100
         * unplayed candidates.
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
