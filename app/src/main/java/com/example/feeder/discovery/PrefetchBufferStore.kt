package com.example.feeder.discovery

import com.example.feeder.discovery.instagram.InstagramSessionStore

import android.content.Context
import android.util.Log
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val PREFETCH_TAG = "FeederPrefetch"

/** In-process cancel token invalidating an in-flight prefetch immediately. */
class PrefetchCancelToken {
    private val generation = java.util.concurrent.atomic.AtomicLong(0L)
    fun current(): Long = generation.get()
    fun bump(): Long = generation.incrementAndGet()
    fun isCancelled(startToken: Long): Boolean = generation.get() != startToken
}

/** Persisted prefetch buffer store (`discovery_prefetch_buffer` SharedPreferences). */
object PrefetchBufferStore {
    private const val PREFS = "discovery_prefetch_buffer"
    private const val KEY_STATE = "state"

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun load(context: Context): PrefetchBufferState {
        val raw = runCatching { prefs(context).getString(KEY_STATE, null) }.getOrNull()
        return PrefetchBufferPolicy.decode(raw)
    }

    @Synchronized
    fun save(context: Context, state: PrefetchBufferState): Boolean = runCatching {
        prefs(context).edit()
            .putString(KEY_STATE, PrefetchBufferPolicy.encode(state))
            .commit()
    }.getOrDefault(false)

    @Synchronized
    fun clear(context: Context, reason: String) {
        val current = load(context)
        if (current.items.isEmpty() && current.menuRevision < 0L && current.fingerprint.isBlank()) return
        runCatching { prefs(context).edit().remove(KEY_STATE).commit() }
        Log.i(
            PREFETCH_TAG,
            "prefetch buffer cleared reason=$reason items=${current.items.size} " +
                "revision=${current.menuRevision}",
        )
    }

    /** Cancel any in-flight scheduled prefetch and drop the stale buffer. */
    fun invalidate(context: Context, reason: String) {
        runCatching { PrefetchScheduler.cancel(context, reason) }
        runCatching { clear(context, reason) }
    }

    fun currentHistoryEntries(context: Context): List<QueryHistoryEntry> =
        load(context).items.flatMap { it.historyEntries }
}

/** Foreground-only WorkManager scheduling for the background prefetch worker. */
object PrefetchScheduler {
    const val ONE_OFF_NAME = "discovery_prefetch_one_off"
    const val PERIODIC_NAME = "discovery_prefetch_periodic"

    internal val cancelToken = PrefetchCancelToken()

    @Volatile
    var appForeground: Boolean = false
        private set

    fun markForeground(foreground: Boolean) {
        appForeground = foreground
    }

    fun currentToken(): Long = cancelToken.current()

    fun isCancelled(startToken: Long): Boolean = cancelToken.isCancelled(startToken)

    fun schedule(context: Context, reason: String) {
        runCatching {
            val request = androidx.work.OneTimeWorkRequestBuilder<DiscoveryWorker>()
                .setConstraints(DiscoveryWorker.prefetchConstraints())
                .setInputData(
                    androidx.work.Data.Builder()
                        .putString(DiscoveryWorker.KEY_MODE_PUBLIC, DiscoveryWorker.MODE_PREFETCH)
                        .build(),
                )
                .addTag(DiscoveryWorker.WORKER_TAG)
                .addTag("DiscoveryPrefetch")
                .build()
            androidx.work.WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(
                    ONE_OFF_NAME,
                    androidx.work.ExistingWorkPolicy.KEEP,
                    request,
                )
            Log.i(PREFETCH_TAG, "prefetch scheduled reason=$reason foreground=$appForeground")
        }.onFailure { error ->
            Log.w(PREFETCH_TAG, "prefetch schedule failed reason=$reason", error)
        }
    }

    fun schedulePeriodic(context: Context) {
        runCatching {
            val request = androidx.work.PeriodicWorkRequestBuilder<DiscoveryWorker>(
                20,
                java.util.concurrent.TimeUnit.MINUTES,
            )
                .setConstraints(DiscoveryWorker.prefetchConstraints())
                .setInputData(
                    androidx.work.Data.Builder()
                        .putString(DiscoveryWorker.KEY_MODE_PUBLIC, DiscoveryWorker.MODE_PREFETCH)
                        .build(),
                )
                .addTag(DiscoveryWorker.WORKER_TAG)
                .addTag("DiscoveryPrefetch")
                .build()
            androidx.work.WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(
                    PERIODIC_NAME,
                    androidx.work.ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            Log.i(PREFETCH_TAG, "prefetch periodic scheduled")
        }.onFailure { error ->
            Log.w(PREFETCH_TAG, "prefetch periodic schedule failed", error)
        }
    }

    fun cancel(context: Context, reason: String) {
        val token = cancelToken.bump()
        runCatching {
            androidx.work.WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork(ONE_OFF_NAME)
        }
        Log.i(PREFETCH_TAG, "prefetch cancelled token=$token reason=$reason")
    }
}

data class PrefetchSwapResult(
    val menuRevision: Long,
    val fingerprint: String,
    val weights: Map<String, Double>,
    val itemsBySource: Map<String, List<FeedItem>>,
    val historyEntries: List<QueryHistoryEntry>,
    val inserted: Int,
    val itemCount: Int,
    val capacity: Int,
    val elapsedMs: Long,
) {
    val flatItems: List<FeedItem> get() = PrefetchBufferPolicy.PREFETCH_SOURCES
        .flatMap { itemsBySource[it].orEmpty() }
}

/**
 * Atomic early swap of a validated prefetch buffer into the active pool.
 * Runs before graph planning in a Refeed so the UI sees the buffer immediately;
 * Reddit/X and any partial deficits are filled live afterward.
 */
object PrefetchSwap {
    private val swapMutex = Mutex()

    suspend fun trySwap(
        context: Context,
        storage: FeedStorage,
        historyStore: QueryHistoryStore,
        startMenuRevision: Long,
        nowMs: Long,
    ): PrefetchSwapResult? = swapMutex.withLock {
        val startedNanos = System.nanoTime()
        val state = PrefetchBufferStore.load(context)
        if (state.items.isEmpty()) return@withLock null
        val profile = runCatching { storage.loadUserProfile() }.getOrNull() ?: return@withLock null
        val settings = runCatching { storage.loadAppSettings() }.getOrNull() ?: return@withLock null
        // Health-adjusted weights (e.g. paused Instagram) MUST match what the
        // prefetch worker used to build the buffer; raw configured weights made
        // every swap fail the fingerprint check and lose the instant early swap.
        val diagnostics = DiscoveryTelemetry.state.value
        val weights = SourceHealthPolicy.discoveryWeights(
            SourceWeightPolicy.sanitize(settings.sourceWeights),
            diagnostics,
            nowMs,
            InstagramSessionStore.isConnectedNow(),
        )
        val targets = PrefetchBufferPolicy.targetSlots(weights)
        val fingerprint = PrefetchBufferPolicy.fingerprint(profile, settings, weights)
        val failure = PrefetchBufferPolicy.validationFailure(
            state = state,
            expectedRevision = startMenuRevision,
            expectedFingerprint = fingerprint,
            expectedTargets = targets,
            nowMs = nowMs,
        )
        if (failure != null) {
            Log.i(
                PREFETCH_TAG,
                "prefetch swap skipped reason=$failure revision=${state.menuRevision} " +
                    "expectedRevision=$startMenuRevision items=${state.items.size} capacity=${state.capacity}",
            )
            PrefetchBufferStore.clear(context, "invalid_$failure")
            return@withLock null
        }
        val plan = PrefetchBufferPolicy.prepareSwap(
            state = state,
            expectedRevision = startMenuRevision,
            expectedFingerprint = fingerprint,
            expectedTargets = targets,
            nowMs = nowMs,
        ) ?: return@withLock null
        if (MenuMutationStore(context.applicationContext).currentRevision() != startMenuRevision) {
            PrefetchBufferStore.clear(context, "menu_revision_race")
            return@withLock null
        }
        val inserted = try {
            storage.replaceUnplayedForSources(plan.sources, plan.itemsBySource.values.flatten())
        } catch (error: Exception) {
            Log.w(PREFETCH_TAG, "prefetch swap storage replace failed; keeping buffer", error)
            return@withLock null
        }
        runCatching {
            historyStore.appendEntries(plan.historyEntries)
        }.onFailure { error ->
            Log.w(PREFETCH_TAG, "prefetch history append failed", error)
        }
        PrefetchBufferStore.clear(context, "consumed")
        val elapsedMs = ((System.nanoTime() - startedNanos).coerceAtLeast(0L) / 1_000_000L)
        Log.i(
            PREFETCH_TAG,
            "prefetch swap applied elapsedMs=$elapsedMs inserted=$inserted items=${plan.itemCount}/" +
                "${targets.values.sum()} bySource=${plan.itemsBySource.mapValues { it.value.size }} " +
                "history=${plan.historyEntries.size} revision=$startMenuRevision " +
                "fingerprint=${fingerprint.take(12)}",
        )
        PrefetchSwapResult(
            menuRevision = startMenuRevision,
            fingerprint = fingerprint,
            weights = weights,
            itemsBySource = plan.itemsBySource,
            historyEntries = plan.historyEntries,
            inserted = inserted,
            itemCount = plan.itemCount,
            capacity = targets.values.sum(),
            elapsedMs = elapsedMs,
        )
    }
}
