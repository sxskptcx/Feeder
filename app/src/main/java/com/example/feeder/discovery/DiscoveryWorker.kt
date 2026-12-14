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

/** TikTok cooldown: at most 5-6 links every few hours. */
object TikTokCooldown {
    private val lastFetch = java.util.concurrent.atomic.AtomicLong(0L)
    /** Minimum ms between TikTok discovery batches (~3 hours). */
    const val MIN_INTERVAL_MS = 3L * 60L * 60L * 1000L
    const val MAX_PER_BATCH = 6

    fun canFetch(): Boolean =
        System.currentTimeMillis() - lastFetch.get() >= MIN_INTERVAL_MS

    fun markFetched() { lastFetch.set(System.currentTimeMillis()) }
}

/**
 * Tracks when each platform was last polled, enforcing strict per-platform
 * cooldowns so no platform is hit aggressively. Stored in-memory (process
 * lifetime); on process restart all cooldowns reset, which is safe
 * (conservative).
 */
class PlatformCooldowns {
    private val lastPolled = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Minimum ms between polls for each platform. */
    private fun minIntervalMs(source: String): Long = when (source) {
        "TIKTOK" -> TikTokCooldown.MIN_INTERVAL_MS
        "INSTAGRAM" -> 30L * 60L * 1000L // 30 min
        "X" -> 15L * 60L * 1000L // 15 min
        "REDDIT" -> 10L * 60L * 1000L // 10 min
        "YOUTUBE" -> 5L * 60L * 1000L // 5 min
        else -> 5L * 60L * 1000L
    }

    fun canPoll(source: String): Boolean {
        val last = lastPolled[source] ?: 0L
        return System.currentTimeMillis() - last >= minIntervalMs(source)
    }

    fun markPolled(source: String) {
        lastPolled[source] = System.currentTimeMillis()
        if (source == "TIKTOK") TikTokCooldown.markFetched()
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
    private val cooldowns = PlatformCooldowns()

    override suspend fun doWork(): Result {
        return withContext(Dispatchers.IO) {
            discover()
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
        if (!cooldowns.canPoll(source)) return 0

        val candidates = when (source) {
            "YOUTUBE" -> fetchYouTube(limit)
            "REDDIT" -> fetchReddit(limit)
            "X" -> fetchX(limit)
            "INSTAGRAM" -> fetchInstagram(limit)
            "TIKTOK" -> fetchTikTok(limit)
            else -> emptyList()
        }

        cooldowns.markPolled(source)
        if (candidates.isNotEmpty()) {
            storage.saveCandidates(candidates) // replaces entire pool
        }
        return candidates.size
    }

    // ------------------------------------------------------------------
    // Platform fetchers — Phase 2 stubs.
    //
    // Each returns a list of FeedItem rows with clean page URLs and metadata.
    // The actual network fetching per platform (YouTube RSS, Reddit .json,
    // Nitter RSS, yt-dlp flat-playlist, TikTok pages) is wired here.
    // Stream URL resolution is deferred to just-in-time playback.
    // ------------------------------------------------------------------

    private suspend fun fetchYouTube(limit: Int): List<FeedItem> {
        // TODO(Phase 2): Pull public channel RSS feeds and Piped/Invidious JSON
        // search endpoints. Return short videos and 20+ minute documentaries.
        return emptyList()
    }

    private suspend fun fetchReddit(limit: Int): List<FeedItem> {
        // TODO(Phase 2): Fetch public .json subreddit/search endpoints for
        // video posts, titles, and scores.
        return emptyList()
    }

    private suspend fun fetchX(limit: Int): List<FeedItem> {
        // TODO(Phase 2): Pull topic/creator feeds via Nitter RSS instances.
        return emptyList()
    }

    private suspend fun fetchInstagram(limit: Int): List<FeedItem> {
        // TODO(Phase 2): Fetch public creator Reels via yt-dlp flat-playlist.
        return emptyList()
    }

    private suspend fun fetchTikTok(limit: Int): List<FeedItem> {
        // TODO(Phase 2): Fetch small batches from public creator pages via
        // unauthenticated yt-dlp, respecting strict cooldowns.
        return emptyList()
    }

    companion object {
        const val WORKER_TAG = "DiscoveryWorker"

        /** Enqueue a one-off discovery work request. */
        fun enqueue(context: Context) {
            androidx.work.WorkManager.getInstance(context)
                .enqueue(
                    androidx.work.OneTimeWorkRequestBuilder<DiscoveryWorker>()
                        .build(),
                )
        }
    }
}
