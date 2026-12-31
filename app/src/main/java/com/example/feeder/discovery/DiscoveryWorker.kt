package com.example.feeder.discovery

import com.example.feeder.discovery.engine.DiscoveryMenuProjection
import com.example.feeder.discovery.engine.DiscoveryPlanner
import com.example.feeder.discovery.engine.EngineKeyValueStore
import com.example.feeder.discovery.engine.EnginePlan
import com.example.feeder.discovery.engine.EnginePlatformAdapters
import com.example.feeder.discovery.engine.EngineQuery
import com.example.feeder.discovery.engine.EngineQueryService
import com.example.feeder.discovery.engine.FunnelBuilder
import com.example.feeder.discovery.engine.InMemoryEngineKeyValueStore
import com.example.feeder.discovery.engine.FunnelTelemetry
import com.example.feeder.discovery.engine.QueryOrigin
import com.example.feeder.discovery.engine.QueryRotationStore
import com.example.feeder.discovery.engine.RedditEngine
import com.example.feeder.discovery.engine.SharedPrefsEngineKeyValueStore
import com.example.feeder.discovery.engine.SubredditYieldStore
import com.example.feeder.discovery.engine.SuggestClient
import com.example.feeder.discovery.engine.TikTokEngine
import com.example.feeder.discovery.engine.TopicClass
import com.example.feeder.discovery.engine.TopicMemoryStore
import com.example.feeder.discovery.instagram.InstagramSessionStore

import android.app.ActivityManager
import android.content.Context
import com.example.feeder.util.AppMemoryPressure
import com.example.feeder.util.MemoryPressurePolicy
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.StoredAppSettings
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/**
 * Rolling discovery pool targets (alias of [DiscoveryPolicy] / [PoolQuotaPolicy]).
 */
object PoolTargets {
    const val LOW_WATER_MARK = DiscoveryPolicy.LOW_WATER_MARK
    const val HIGH_WATER_MARK = DiscoveryPolicy.HIGH_WATER_MARK
    const val BATCH_SIZE = DiscoveryPolicy.BATCH_SIZE
}

/**
 * Per-endpoint health persisted in `discovery_cooldowns` SharedPreferences.
 * Empty yield is neutral (pacing only); 429 is a short transient backoff;
 * network/parse failures back off up to an hour and are never permanent.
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
                consecutiveLowYield = prefs.getInt("low_$k", 0),
                disabled = prefs.getBoolean("off_$k", false),
            )
        }

    /** Least-recently-used ready endpoint, or the soonest wait. */
    fun choose(
        source: String,
        ignoreCooldown: Boolean = false,
    ): EndpointBudgetPolicy.Decision =
        EndpointBudgetPolicy.choose(
            source,
            endpoints(source),
            System.currentTimeMillis(),
            ignoreCooldown = ignoreCooldown,
        )

    /** Records one endpoint use; failures grow only that endpoint's backoff. */
    fun record(source: String, endpointId: String, success: Boolean) {
        recordOutcome(
            source,
            endpointId,
            if (success) EndpointBudgetPolicy.Outcome.SUCCESS else EndpointBudgetPolicy.Outcome.EMPTY,
        )
    }

    fun recordOutcome(
        source: String,
        endpointId: String,
        outcome: EndpointBudgetPolicy.Outcome,
    ) {
        val current = endpoints(source).firstOrNull { it.id == endpointId } ?: return
        val updated = EndpointBudgetPolicy.recordOutcome(
            current,
            outcome,
            System.currentTimeMillis(),
        )
        persist(updated)
    }

    /** Clears health/backoff for a source (manual Refeed / circuit reset). */
    fun reset(source: String) {
        val editor = prefs.edit()
        val ids = buildList {
            addAll(EndpointBudgetPolicy.DEFAULT_POOLS[source].orEmpty().map { it.id })
            if (source.uppercase() == "X") add(EndpointBudgetPolicy.X_RESOLVER)
        }
        for (id in ids) {
            val k = key(source, id)
            editor.remove("last_$k")
            editor.remove("cool_$k")
            editor.remove("fail_$k")
            editor.remove("low_$k")
            editor.remove("off_$k")
        }
        editor.apply()
    }

    /**
     * A standalone persisted budget outside the platform pools - the feed's
     * embed player is effectively an endpoint too.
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
            consecutiveLowYield = prefs.getInt("low_$k", 0),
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
        persist(updated)
    }

    fun recordStandaloneOutcome(
        endpoint: EndpointBudgetPolicy.Endpoint,
        outcome: EndpointBudgetPolicy.Outcome,
    ) {
        val updated = EndpointBudgetPolicy.recordOutcome(
            endpoint,
            outcome,
            System.currentTimeMillis(),
        )
        persist(updated)
    }

    private fun persist(updated: EndpointBudgetPolicy.Endpoint) {
        val k = key(updated.source, updated.id)
        prefs.edit()
            .putLong("last_$k", updated.lastUsedAt)
            .putLong("cool_$k", updated.cooldownMs)
            .putInt("fail_$k", updated.consecutiveFailures)
            .putInt("low_$k", updated.consecutiveLowYield)
            .putBoolean("off_$k", updated.disabled)
            .apply()
    }

    private fun key(source: String, endpointId: String) = "${source}_$endpointId"

    companion object {
        private const val PREFS_NAME = "discovery_cooldowns"
    }
}

/**
 * WorkManager worker that maintains the 50-candidate pool with fixed balanced
 * per-source quotas (Reddit 13 / YouTube 10 / X 9 / Instagram 9 / TikTok 9).
 * One run builds the query mix once, computes exact per-source deficits, runs
 * only short sources concurrently with bounded deadlines, trims to quota, and
 * repeats only remaining deficits. Normal fills and Refeed both commit each
 * healthy source progressively (`appendWithNewIds` / `replaceUnplayedForSources`);
 * Refeed is a bounded progressive per-platform update, not a silent
 * all-or-nothing generation swap.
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
    /** Attempted queries per platform within one discovery run (cross-round). */
    private val dispatchedInRun = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    private data class RunSnapshot(
        val profile: StoredUserProfile,
        val settings: StoredAppSettings,
        val allowedLanguages: List<String>,
        val weights: Map<String, Double>,
        val dials: SourceFetchPlanPolicy.FetchDials,
        val recentHistoryEntries: List<QueryHistoryEntry>,
        val tombstones: MenuTopicTombstones,
        val menuRevision: Long,
        /** New dynamic engine plan (category-free, strictly scoped). */
        val enginePlan: EnginePlan = EnginePlan(emptyMap(), emptyMap(), emptyList(), false),
        /** Dynamic query service with live suggest + persistent topic memory. */
        val queryService: EngineQueryService? = null,
        val yieldStore: SubredditYieldStore? = null,
    )

    override suspend fun doWork(): Result {
        DiscoveryTelemetry.init(applicationContext)
        DiscoveryLedger.init(applicationContext)
        PlatformFetchers.initNonVideoCache(applicationContext)
        // Heavy bundled subreddit index is loaded lazily only when a Reddit
        // generic topic actually needs subreddit discovery (never for
        // non-Reddit prefetch or explicit-only menus).
        CreatorFetcher.init(applicationContext)
        runCatching { InstagramSessionStore.refresh(applicationContext) }
        runCatching { com.example.feeder.discovery.reddit.RedditSessionStore.refresh(applicationContext) }
        val requestedMode = inputData.getString(KEY_MODE_PUBLIC)
        val prefetch = requestedMode == MODE_PREFETCH
        val startPrefetchToken: Long
        if (prefetch) {
            if (!PrefetchScheduler.appForeground) {
                android.util.Log.i(WORKER_TAG, "prefetch skipped: app not foreground")
                return Result.success()
            }
            startPrefetchToken = PrefetchScheduler.currentToken()
            if (PrefetchScheduler.isCancelled(startPrefetchToken)) {
                android.util.Log.i(WORKER_TAG, "prefetch skipped: cancelled before start")
                return Result.success()
            }
            if (prefetchShouldDefer()) {
                android.util.Log.i(WORKER_TAG, "prefetch skipped: memory pressure")
                return Result.success()
            }
        } else {
            // A manual Refeed always wins over a background prefetch. Ordinary
            // background top-up fills must NOT cancel an in-flight prefetch:
            // persistent deficits (e.g. X/Reddit) otherwise retry-cancel every
            // prefetch cycle so a buffer can never complete. They serialize on
            // RUN_MUTEX instead.
            if (requestedMode == MODE_REFEED) {
                PrefetchScheduler.cancel(applicationContext, "live_refeed")
            }
            startPrefetchToken = -1L
        }
        // A manual Refeed waits out the cancelled predecessor's cleanup
        // instead of bouncing into a WorkManager backoff retry (Bug 3).
        val waitMs = if (requestedMode == MODE_REFEED) REFEED_RUN_WAIT_MS else RUN_WAIT_MS
        var lockHeld = false
        try {
            val acquired = try {
                withTimeoutOrNull(waitMs) {
                    while (true) {
                        if (RUN_MUTEX.tryLock()) {
                            lockHeld = true
                            return@withTimeoutOrNull true
                        }
                        delay(100)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                } == true
            } catch (cancelled: CancellationException) {
                // Cancellation racing with tryLock(): if the mutex was
                // acquired just before cancellation, release it here.
                if (lockHeld) runCatching { RUN_MUTEX.unlock() }
                throw cancelled
            }
            if (!acquired) {
                if (prefetch) return Result.success()
                return Result.retry()
            }
            val refeedRequestId = inputData.getLong(KEY_REFEED_REQUEST_ID, 0L)
            if (requestedMode == MODE_REFEED &&
                !DiscoveryRefeedPolicy.isLatestRefeedRequest(refeedRequestId, REFEED_REQUEST_IDS.get())
            ) {
                android.util.Log.i(
                    WORKER_TAG,
                    "Skipping superseded Refeed request=$refeedRequestId " +
                        "latest=${REFEED_REQUEST_IDS.get()}",
                )
                return Result.success()
            }
            return withContext(Dispatchers.IO) {
                if (prefetch) {
                    if (!PrefetchScheduler.appForeground ||
                        PrefetchScheduler.isCancelled(startPrefetchToken)
                    ) {
                        android.util.Log.i(WORKER_TAG, "prefetch skipped: cancelled after gate")
                        Result.success()
                    } else {
                        discoverPrefetch(startPrefetchToken)
                    }
                } else {
                    discover()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            if (lockHeld) {
                try {
                    RUN_MUTEX.unlock()
                } catch (_: Exception) {
                    // Mutex already unlocked.
                }
            }
            DiscoveryTelemetry.stopIfRunning()
        }
    }

    private fun elapsedMsSince(startNanos: Long): Long =
        ((System.nanoTime() - startNanos).coerceAtLeast(0L) / 1_000_000L)

    private suspend fun loadSnapshot(
        now: Long,
        menuRevision: Long,
        tombstones: MenuTopicTombstones,
        extraHistoryEntries: List<QueryHistoryEntry> = emptyList(),
    ): RunSnapshot {
        val settingsStart = System.nanoTime()
        val settings = try {
            storage.loadAppSettings()
        } catch (error: Exception) {
            android.util.Log.w(WORKER_TAG, "Settings unavailable; defaults", error)
            StoredAppSettings()
        }
        val settingsMs = elapsedMsSince(settingsStart)
        val profileStart = System.nanoTime()
        val profile = try {
            storage.loadUserProfile()
        } catch (error: Exception) {
            android.util.Log.w(WORKER_TAG, "Profile unavailable; defaults", error)
            StoredUserProfile()
        }
        val profileMs = elapsedMsSince(profileStart)
        val allowed = settings.allowedLanguages
        val configuredWeights = SourceWeightPolicy.sanitize(settings.sourceWeights)
        val diagnostics = DiscoveryTelemetry.state.value
        val weights = SourceHealthPolicy.discoveryWeights(
            configuredWeights,
            diagnostics,
            now,
            InstagramSessionStore.isConnectedNow(),
        )
        val recentEntries = try {
            QueryHistoryStore(applicationContext).recentEntries(now)
        } catch (_: Exception) {
            emptyList()
        }
        val planningStart = System.nanoTime()
        val projection = DiscoveryMenuProjection.from(profile)
        val enginePlan = DiscoveryPlanner.planItems(
            items = projection,
            weights = weights,
            totalTarget = PoolQuotaPolicy.TOTAL,
            random = Random(now),
        )
        val memoryPrefs = applicationContext.getSharedPreferences("engine_topic_memory_v2", Context.MODE_PRIVATE)
        val rotationPrefs = applicationContext.getSharedPreferences("engine_query_rotation_v2", Context.MODE_PRIVATE)
        val yieldPrefs = applicationContext.getSharedPreferences("engine_subreddit_yield_v2", Context.MODE_PRIVATE)
        val memory = TopicMemoryStore(
            SharedPrefsEngineKeyValueStore(memoryPrefs),
            clockMs = { System.currentTimeMillis() },
        )
        val rotation = QueryRotationStore(SharedPrefsEngineKeyValueStore(rotationPrefs))
        val queryService = EngineQueryService(
            suggest = SuggestClient(),
            memory = memory,
            rotation = rotation,
            clockMs = { System.currentTimeMillis() },
        )
        val yieldStore = SubredditYieldStore(SharedPrefsEngineKeyValueStore(yieldPrefs))
        val planningMs = elapsedMsSince(planningStart)
        val dials = SourceFetchPlanPolicy.FetchDials(
            formatMix = profile.formatMix,
            popularityMix = profile.popularityMix,
            allowedLanguages = allowed,
            timeRange = profile.timeRange,
            timeRangeCutoffMs = profile.timeRange.cutoffEpochMs(now),
            comfortMix = profile.comfortMix,
        )
        android.util.Log.i(
            WORKER_TAG,
            "engine snapshot items=${projection.size} open=${enginePlan.openDiscovery} " +
                "platforms=" + enginePlan.platforms.mapValues { (_, p) ->
                    "g=${p.genericItems.size},e=${p.explicitItems.size},q=${p.queryBudget},t=${p.targetQuota}"
                } + " settingsMs=$settingsMs profileMs=$profileMs planningMs=$planningMs",
        )
        return RunSnapshot(
            profile = profile,
            settings = settings,
            allowedLanguages = allowed,
            weights = weights,
            dials = dials,
            recentHistoryEntries = recentEntries,
            tombstones = tombstones,
            menuRevision = menuRevision,
            enginePlan = enginePlan,
            queryService = queryService,
            yieldStore = yieldStore,
        )
    }

    private suspend fun discover(): Result {
        dispatchedInRun.clear()
        val now = System.currentTimeMillis()
        val startMenuRevision = MenuMutationStore(applicationContext).currentRevision()
        DiscoveryLedger.reconcileMenuRevision(applicationContext, startMenuRevision, now)
        val tombstones = MenuTopicTombstoneStore(applicationContext).load(now)
        val seenUrlStore = SeenVideoUrlStore(applicationContext)
        val seenEntriesAtStart = seenUrlStore.loadEntries(now)
        val committedSeenUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val committedSeenBySource = java.util.concurrent.ConcurrentHashMap<String, String>()
        fun menuRevisionChanged(): Boolean =
            MenuMutationStore(applicationContext).currentRevision() != startMenuRevision
        // Persisted ledger state keeps retries/process-death restarts in Refeed
        // mode even if a background fill worker was enqueued in parallel.
        val refeed = inputData.getString(KEY_MODE_PUBLIC) == MODE_REFEED ||
            DiscoveryLedger.current().refeedPending
        var refeedOpen = refeed
        fun finishRefeed(deficits: Map<String, Int>) {
            if (!refeedOpen) return
            if (menuRevisionChanged()) {
                android.util.Log.i(
                    WORKER_TAG,
                    "Discarding stale refeed finish: menu revision changed from " +
                        "$startMenuRevision to ${MenuMutationStore(applicationContext).currentRevision()}",
                )
                refeedOpen = false
                return
            }
            DiscoveryLedger.recordRefeedFinished(applicationContext, deficits)
            refeedOpen = false
        }
        android.util.Log.i(
            WORKER_TAG,
            "worker start mode=${if (refeed) "REFEED" else "fill"} " +
                "input=${inputData.getString(KEY_MODE_PUBLIC) ?: "-"}",
        )
        try {
            try {
                storage.runMaintenance()
            } catch (error: Exception) {
                android.util.Log.w(WORKER_TAG, "Storage maintenance failed", error)
            }
            if (refeed) {
                // Manual Refeed resets circuit health and dead-query suppression
                // and bypasses endpoint cooldowns for this fill round.
                for (source in SourceWeightPolicy.SOURCES) cooldowns.reset(source)
                DiscoveryLedger.resetQueryFailures(applicationContext)
            }
            // Phase 7.6: swap a validated background prefetch buffer BEFORE the
            // expensive graph snapshot so the UI sees fresh YT/IG/TT immediately.
            var earlySwap: PrefetchSwapResult? = null
            if (refeed) {
                earlySwap = PrefetchSwap.trySwap(
                    context = applicationContext,
                    storage = storage,
                    historyStore = QueryHistoryStore(applicationContext),
                    startMenuRevision = startMenuRevision,
                    nowMs = now,
                )
                if (earlySwap != null) {
                    val swappedCounts = earlySwap.itemsBySource.mapValues { it.value.size }
                    val swappedDeficits = PoolQuotaPolicy.deficits(swappedCounts, earlySwap.weights)
                    DiscoveryLedger.recordProgressiveCommit(
                        applicationContext,
                        "PREFETCH",
                        earlySwap.flatItems,
                        swappedDeficits,
                        now,
                        startMenuRevision,
                    )
                    android.util.Log.i(
                        WORKER_TAG,
                        "prefetch swap early committed items=${earlySwap.itemCount}/" +
                            "${earlySwap.capacity} elapsedMs=${earlySwap.elapsedMs} " +
                            "deficits=${swappedDeficits.filterValues { it > 0 }}",
                    )
                }
            }
            // Phase 8.0b: empty-menu Reddit direct browse does not need the
            // entity graph (no queries are routed to REDDIT). Start it in
            // parallel with graph planning so live REDDIT overlaps the
            // snapshot instead of waiting behind it.
            val redditPrestart: Deferred<FetchResult>? = null
            val snapshotStartedNanos = System.nanoTime()
            val snapshot = loadSnapshot(now, startMenuRevision, tombstones)
            val snapshotElapsedMs = ((System.nanoTime() - snapshotStartedNanos).coerceAtLeast(0L) / 1_000_000L)
            val platformSummary = snapshot.enginePlan.platforms.mapValues { (_, p) ->
                "g=${p.genericItems.size},e=${p.explicitItems.size},q=${p.queryBudget},t=${p.targetQuota}"
            }
            android.util.Log.i(
                WORKER_TAG,
                "load snapshot mode=${if (refeed) "REFEED" else "fill"} " +
                    "elapsedMs=$snapshotElapsedMs platforms=$platformSummary " +
                    "history=${snapshot.recentHistoryEntries.size} revision=$startMenuRevision",
            )
            DiscoveryTelemetry.runStarted(snapshot.allowedLanguages)
            // Keep the ledger's menu revision aligned with this run snapshot.
            if (DiscoveryLedger.current().menuRevision != startMenuRevision) {
                DiscoveryLedger.reconcileMenuRevision(applicationContext, startMenuRevision, now)
            }
            val weights = snapshot.weights
            val targets = PoolQuotaPolicy.targets(weights)
            if (weights.values.none { it > 0.0 }) {
                DiscoveryTelemetry.runSkipped("no active sources")
                finishRefeed(emptyMap())
                return successData(0, "no active sources")
            }
            // Rebalance any over-target rows left by old weights/generations
            // (e.g. IG/TikTok at 20 each under old equal weights) before
            // computing deficits, so the pool converges to the exact quota.
            val trimmed = try {
                storage.trimUnplayedToTargets(targets)
            } catch (error: Exception) {
                android.util.Log.w(WORKER_TAG, "Pool trim failed", error)
                0
            }
            if (trimmed > 0) {
                android.util.Log.i(
                    WORKER_TAG,
                    "Pool trim removed $trimmed over-target unplayed rows for targets=$targets",
                )
            }
            val existingRows = try {
                storage.loadCandidates()
            } catch (error: Exception) {
                emptyList()
            }
            // During a refeed the active sources' old unplayed generation is
            // being replaced, so its own URLs must not block re-inserting the
            // same verified candidates (HTTP-cached SERPs often return them).
            // Played/rejected rows still block reuse.
            val refeedActive = if (refeed) {
                SourceWeightPolicy.SOURCES.filter { (targets[it] ?: 0) > 0 }.toSet()
            } else {
                emptySet()
            }
            val existingUrls = DiscoveryRefeedPolicy.existingUrlsFor(
                rows = existingRows,
                refeed = refeed,
                activeSources = refeedActive,
            ).toMutableSet()
            // Persisted seen URLs + existing active rows always block staging
            // for every platform (including legacy pre-7.2 pool rows).
            val existingActiveUrls = existingRows.asSequence()
                .filter { !it.played && !it.rejected && it.pageUrl.isNotBlank() }
                .map { it.pageUrl }
                .toList()
            val activePoolUrls = existingActiveUrls.toHashSet()
            val rejectedUrls = existingRows.asSequence()
                .filter { it.rejected && it.pageUrl.isNotBlank() }
                .map { it.pageUrl }
                .toHashSet()
            // Hard blockers never recycle: active unplayed pool, rejected rows,
            // existing played/inactive rows, and recent seen history. Stale seen
            // entries outside this set may backfill deficits in fetchSource().
            val recentSeenUrls = SeenUrlPolicy.recentSeenUrls(seenEntriesAtStart, now)
            existingUrls.addAll(activePoolUrls)
            existingUrls.addAll(rejectedUrls)
            existingUrls.addAll(recentSeenUrls)
            val activeSourceByUrl = existingRows.asSequence()
                .filter { !it.played && !it.rejected && it.pageUrl.isNotBlank() }
                .associate { it.pageUrl to it.source.uppercase() }
            val currentCounts = existingRows
                .asSequence()
                .filter { !it.played && !it.rejected }
                .groupingBy { it.source.uppercase() }
                .eachCount()
            if (!refeed && !PoolQuotaPolicy.needsRefill(currentCounts, weights)) {
                DiscoveryTelemetry.runSkipped("pool balanced at quota")
                return successData(0, "pool balanced at quota")
            }
            val ledgerBefore = DiscoveryLedger.current()
            val priorStaged = if (earlySwap == null && refeed && !menuRevisionChanged() &&
                ledgerBefore.menuRevision == startMenuRevision &&
                ledgerBefore.stagedMenuRevision == startMenuRevision
            ) {
                ledgerBefore.stagedItems
                    .filter { it.source.uppercase() in weights }
                    .filter { !it.played && !it.rejected }
                    .distinctBy { it.pageUrl }
            } else {
                emptyList()
            }
            for (item in priorStaged) existingUrls.add(item.pageUrl)
            if (earlySwap != null) {
                for (item in earlySwap.flatItems) {
                    if (item.pageUrl.isNotBlank()) {
                        existingUrls.add(item.pageUrl)
                        committedSeenUrls.add(item.pageUrl)
                        committedSeenBySource[item.pageUrl] = item.source.uppercase()
                    }
                }
            }
            val redditSubredditsInRun = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            for (row in existingRows) {
                if (row.source.equals("REDDIT", ignoreCase = true) && !row.played && !row.rejected) {
                    RedditNsfwPolicy.subredditOf(row.pageUrl).takeIf { it.isNotBlank() }?.let {
                        redditSubredditsInRun += it
                    }
                }
            }
            for (item in priorStaged) {
                if (item.source.equals("REDDIT", ignoreCase = true)) {
                    RedditNsfwPolicy.subredditOf(item.pageUrl).takeIf { it.isNotBlank() }?.let {
                        redditSubredditsInRun += it
                    }
                }
            }
            val stagedBySource = LinkedHashMap<String, MutableList<FeedItem>>()
            if (earlySwap != null) {
                for ((source, items) in earlySwap.itemsBySource) {
                    val target = targets[source] ?: 0
                    if (target > 0 && items.isNotEmpty()) {
                        stagedBySource[source] = items.take(target).toMutableList()
                    }
                }
            }
            var insertedTotal = 0
            val insertedBySource = LinkedHashMap<String, Int>()
            val fillCurrent: Map<String, Int>
            if (refeed) {
                // Progressive per-platform Refeed: never wait for all five
                // platforms to hit quota before showing healthy updates.
                val active = SourceWeightPolicy.SOURCES.filter { (targets[it] ?: 0) > 0 }
                val inactive = SourceWeightPolicy.SOURCES.filter { (targets[it] ?: 0) <= 0 }
                if (inactive.isNotEmpty()) {
                    val removed = storage.replaceUnplayedForSources(inactive, emptyList())
                    if (removed > 0) {
                        android.util.Log.i(
                            WORKER_TAG,
                            "Refeed cleared unplayed pool for inactive sources=$inactive",
                        )
                    }
                }
                // Recover/commit any staged new-generation rows left by a
                // process death or the old all-or-nothing refeed implementation.
                val recoveredMenuScores = LinkedHashMap<String, Double>()
                for (source in active) {
                    if (menuRevisionChanged()) break
                    val items = priorStaged
                        .filter { it.source.uppercase() == source }
                        .take(targets[source] ?: 0)
                    if (items.isEmpty()) continue
                    val inserted = storage.replaceUnplayedForSources(listOf(source), items)
                    insertedTotal += inserted
                    insertedBySource[source] = (insertedBySource[source] ?: 0) + inserted
                    stagedBySource[source] = items.toMutableList()
                    recoveredMenuScores[source] =
                        DiscoveryRelevancePolicy.menuMatchQuality(items, snapshot.profile.menuItems)
                    for (item in items) if (item.pageUrl.isNotBlank()) {
                        committedSeenUrls += item.pageUrl
                        committedSeenBySource[item.pageUrl] = item.source.uppercase()
                    }
                }
                if (recoveredMenuScores.isNotEmpty() && !menuRevisionChanged()) {
                    DiscoveryLedger.recordSourceMenuMatches(applicationContext, recoveredMenuScores)
                }
                val stagedCounts = stagedBySource.mapValues { it.value.size }
                val initialDeficits = PoolQuotaPolicy.deficits(stagedCounts, weights)
                if (earlySwap == null) {
                    if (priorStaged.isNotEmpty() && !menuRevisionChanged()) {
                        DiscoveryLedger.recordProgressiveCommit(
                            applicationContext,
                            "recovered",
                            priorStaged,
                            initialDeficits,
                            now,
                        )
                    } else if (!DiscoveryLedger.current().refeedPending && !menuRevisionChanged()) {
                        DiscoveryLedger.recordRefeedPending(applicationContext, initialDeficits, now)
                    } else if (!menuRevisionChanged()) {
                        DiscoveryLedger.recordStaged(
                            applicationContext,
                            emptyList(),
                            initialDeficits,
                            round = 0,
                            now = now,
                        )
                    }
                }
                fillCurrent = stagedCounts
            } else {
                fillCurrent = currentCounts
                val initialDeficits = PoolQuotaPolicy.deficits(currentCounts, weights)
                DiscoveryLedger.recordPending(applicationContext, initialDeficits, 0, now)
            }
            if (snapshot.enginePlan.platforms.values.none { it.hasAnyItems }) {
                redditPrestart?.cancel()
                DiscoveryTelemetry.runSkipped("no discovery queries available")
                if (refeed) {
                    finishRefeed(PoolQuotaPolicy.deficits(stagedBySource.mapValues { it.value.size }, weights))
                }
                return successData(0, "no discovery queries available")
            }
            android.util.Log.i(
                WORKER_TAG,
                "discovery run: ${if (refeed) "REFEED" else "fill"} " +
                    "current=$currentCounts deficits=${PoolQuotaPolicy.deficits(fillCurrent, weights)} weights=$weights",
            )
            val commitMutex = Mutex()
            if (earlySwap != null) {
                for ((source, items) in earlySwap.flatItems.groupBy { it.source.uppercase() }) {
                    val attempted = dispatchedInRun.getOrPut(source) {
                        java.util.concurrent.ConcurrentHashMap.newKeySet()
                    }
                    for (item in items) {
                        val key = QueryHistoryCodec.normalizedKey(item.discoveryQuery)
                        if (key.isNotEmpty()) attempted += key
                    }
                }
            }
            val fill = DiscoveryFillPolicy.fill(
                weights = weights,
                currentCounts = fillCurrent,
                totalTarget = PoolQuotaPolicy.TOTAL,
                // Interactive Refeed (Bug 3): short wall budget so the update
                // chip clears quickly; slow top-ups/retries run in background
                // fills after the Refeed instead of blocking the first batch.
                overallDeadlineMs = if (refeed) {
                    FetchBudgetPolicy.REFEED_HARD_DEADLINE_MS
                } else {
                    FetchBudgetPolicy.HARD_DEADLINE_MS
                },
                deadlineForSource = if (refeed) {
                    FetchBudgetPolicy::refeedSourceDeadlineMs
                } else {
                    FetchBudgetPolicy::sourceDeadlineMs
                },
                maxRounds = DiscoveryFillPolicy.DEFAULT_MAX_ROUNDS,
                existingUrls = existingUrls,
                minCommitItems = DiscoveryFillPolicy.DEFAULT_MIN_COMMIT_ITEMS,
                maxRoundsBySource = if (refeed) {
                    // Single bounded pass per source during an interactive
                    // Refeed (no TikTok 15 s x 2 rounds blocking completion).
                    SourceWeightPolicy.SOURCES.associateWith {
                        FetchBudgetPolicy.refeedMaxRounds(it)
                    }
                } else {
                    // Bounded follow-up rounds for persistent deficits; 429s
                    // break the source immediately inside DiscoveryFillPolicy.
                    mapOf("X" to 2)
                },
                onRound = { round, deficits ->
                    if (!refeed && !menuRevisionChanged()) {
                        DiscoveryLedger.recordPending(applicationContext, deficits, round)
                    }
                    for (source in SourceWeightPolicy.SOURCES) {
                        val target = targets[source] ?: 0
                        val deficit = deficits[source] ?: 0
                        DiscoveryTelemetry.platformProgress(
                            source = source,
                            quota = target,
                            current = (target - deficit).coerceAtLeast(0),
                            deficit = deficit,
                        )
                    }
                },
                prestarted = if (redditPrestart != null) mapOf("REDDIT" to redditPrestart) else emptyMap(),
                onSourceResult = { result ->
                    val source = result.source.uppercase()
                    if (result.items.isNotEmpty()) {
                        commitMutex.withLock {
                            if (menuRevisionChanged()) {
                                android.util.Log.i(
                                    WORKER_TAG,
                                    "Discarded in-flight $source commit: menu revision changed from " +
                                        "$startMenuRevision to ${MenuMutationStore(applicationContext).currentRevision()}",
                                )
                                return@withLock
                            }
                            val blockedSeen = HashSet<String>(existingUrls).apply {
                                addAll(committedSeenUrls)
                            }
                            val freshItems = SeenUrlGate.filterFresh(result.items, blockedSeen)
                            if (freshItems.isEmpty()) return@withLock
                            if (source.equals("REDDIT", ignoreCase = true)) {
                                for (item in freshItems) {
                                    RedditNsfwPolicy.subredditOf(item.pageUrl)
                                        .takeIf { it.isNotBlank() }
                                        ?.let { redditSubredditsInRun += it }
                                }
                            }
                            if (refeed) {
                                val target = targets[source] ?: 0
                                val list = stagedBySource.getOrPut(source) { ArrayList() }
                                for (item in freshItems) {
                                    if (list.size < target) {
                                        list += item
                                        committedSeenUrls += item.pageUrl
                                        committedSeenBySource[item.pageUrl] = source
                                        existingUrls += item.pageUrl
                                    }
                                }
                                val inserted = storage.replaceUnplayedForSources(
                                    listOf(source),
                                    list.toList(),
                                )
                                insertedTotal += inserted
                                insertedBySource[source] =
                                    (insertedBySource[source] ?: 0) + inserted
                                val stagedCounts = stagedBySource.mapValues { it.value.size }
                                val deficitsNow = PoolQuotaPolicy.deficits(stagedCounts, weights)
                                val menuMatch = DiscoveryRelevancePolicy.menuMatchQuality(
                                    list.toList(),
                                    snapshot.profile.menuItems,
                                )
                                DiscoveryLedger.recordProgressiveCommit(
                                    applicationContext,
                                    source,
                                    stagedBySource.values.flatten(),
                                    deficitsNow,
                                )
                                DiscoveryLedger.recordSourceMenuMatches(
                                    applicationContext,
                                    mapOf(source to menuMatch),
                                )
                                DiscoveryTelemetry.platformProgress(
                                    source = source,
                                    quota = target,
                                    current = stagedCounts[source] ?: 0,
                                    deficit = deficitsNow[source] ?: 0,
                                )
                                android.util.Log.i(
                                    WORKER_TAG,
                                    "Refeed progressive commit source=$source " +
                                        "accepted=${freshItems.size} " +
                                        "staged=${list.size}/$target inserted=$inserted " +
                                        "menuMatch=${"%.2f".format(menuMatch)} " +
                                        "remaining=${deficitsNow.filterValues { it > 0 }}",
                                )
                            } else {
                                // Progressive normal fill: commit each healthy
                                // source immediately; a cooling/dead platform
                                // can no longer hold back the others' deficits.
                                val inserted = storage.appendWithNewIds(freshItems)
                                if (inserted > 0) {
                                    freshItems.forEach {
                                        committedSeenUrls += it.pageUrl
                                        committedSeenBySource[it.pageUrl] = source
                                        existingUrls += it.pageUrl
                                    }
                                    insertedTotal += inserted
                                    insertedBySource[source] =
                                        (insertedBySource[source] ?: 0) + inserted
                                    val menuMatch = DiscoveryRelevancePolicy.menuMatchQuality(
                                        freshItems,
                                        snapshot.profile.menuItems,
                                    )
                                    DiscoveryLedger.recordSourceMenuMatches(
                                        applicationContext,
                                        mapOf(source to menuMatch),
                                    )
                                    android.util.Log.i(
                                        WORKER_TAG,
                                        "Fill progressive commit source=$source " +
                                            "accepted=${freshItems.size} inserted=$inserted " +
                                            "menuMatch=${"%.2f".format(menuMatch)}",
                                    )
                                }
                            }
                        }
                    }
                },
                fetch = { source, quota, round ->
                    val upper = source.uppercase()
                    val attempted = dispatchedInRun.getOrPut(upper) {
                        java.util.concurrent.ConcurrentHashMap.newKeySet()
                    }
                    val target = targets[upper] ?: quota
                    val staleEligible = SeenUrlPolicy.staleEligible(
                        entries = seenEntriesAtStart,
                        source = upper,
                        nowMs = now,
                        hardBlocked = HashSet(existingUrls).apply { addAll(committedSeenUrls) },
                    )
                    val fetchExcluded = HashSet(existingUrls).apply {
                        addAll(committedSeenUrls)
                        // Stale history owned by another source stays excluded.
                        for (entry in seenEntriesAtStart) {
                            if (entry.seenAtMs <= now - SeenUrlPolicy.STALE_RECYCLE_AGE_MS &&
                                entry.url !in staleEligible
                            ) {
                                add(entry.url)
                            }
                        }
                    }
                    val rawResult = fetchSource(
                        snapshot = snapshot,
                        source = source,
                        quota = quota,
                        round = round,
                        refeed = refeed,
                        existingUrls = fetchExcluded,
                        attemptedQueries = attempted,
                        excludedRedditSubreddits = redditSubredditsInRun.toSet() +
                            QueryHistoryStore(applicationContext).subredditHistory(now),
                        targetQuota = target,
                    )
                    val menuAliases = menuAliasLookup(snapshot.profile)
                    val activeMenuLabels = menuAliases.values.distinct()
                    fun menuLabelOf(item: com.example.feeder.storage.FeedItem): String {
                        val key = QueryHistoryCodec.normalizedKey(item.discoveryQuery)
                        val known = rawResult.menuItemByQuery[key]
                        if (known != null) return menuLabelFromAliases(known, menuAliases)
                        return menuAliasPrefix(item.discoveryQuery, menuAliases)
                    }
                    fun menuLabelOfQuery(query: String): String {
                        val key = QueryHistoryCodec.normalizedKey(query)
                        val raw = rawResult.menuItemByQuery[key]
                            ?: return ""
                        return menuLabelFromAliases(raw, menuAliases)
                    }
                    // Fair per-menu-item staging with adaptive per-query fan-out:
                    // every active menu item gets a soft fair share before any
                    // healthy item backfills a shortfall.
                    val hardBlockedForStaging = HashSet(existingUrls).apply {
                        addAll(committedSeenUrls)
                    }
                    // Balance the full fetched pool per menu item before applying
                    // the quota, fresh-first/stale-fallback, or deficit backfill.
                    val staged = DiscoveryStagingPolicy.stageBalancedSelection(
                        source = upper,
                        items = rawResult.items,
                        remainingSlots = quota,
                        menuItems = activeMenuLabels,
                        menuItemOf = ::menuLabelOf,
                        hardBlocked = hardBlockedForStaging,
                        staleEligible = staleEligible,
                        random = Random.Default,
                    )
                    val staleRecycled = staged.count { it.pageUrl in staleEligible }
                    val queryItems = rawResult.queries.mapNotNull { query ->
                        menuLabelOfQuery(query).takeIf { it.isNotBlank() }
                    }
                    val stagedItems = staged.mapNotNull { item ->
                        menuLabelOf(item).takeIf { it.isNotBlank() }
                    }
                    android.util.Log.i(
                        WORKER_TAG,
                        "menu distribution source=$upper round=$round " +
                            "queryByItem=${queryItems.groupingBy { it }.eachCount()} " +
                            "queryOrder=${queryItems.distinct()} " +
                            "stagedByItem=${stagedItems.groupingBy { it }.eachCount()} " +
                            "stagedOrder=${stagedItems.distinct()} " +
                            "staleRecycled=$staleRecycled " +
                            "freeQueries=${rawResult.queries.size - queryItems.size} " +
                            "freeStaged=${staged.size - stagedItems.size}",
                    )
                    if (upper == "TIKTOK") {
                        android.util.Log.i(
                            WORKER_TAG,
                            "TikTok funnel round=$round queried=${rawResult.queries.size} -> " +
                                "raw=${rawResult.attempted} -> filtered{lang:${rawResult.languageFiltered}," +
                                "rel:${rawResult.relevanceFiltered},dedupe:${rawResult.deduped}} -> " +
                                "staged=${staged.size} (quota=$quota target=$target)",
                        )
                    }
                    android.util.Log.i(
                        WORKER_TAG,
                        "quota funnel source=$upper round=$round target=$target quota=${quota} " +
                            "queried=${rawResult.queries.size} fetched=${rawResult.attempted} " +
                            "langDropped=${rawResult.languageFiltered} relDropped=${rawResult.relevanceFiltered} " +
                            "returned=${rawResult.items.size} capped=${staged.size} " +
                            "queries=${rawResult.queries.joinToString(" | ")}",
                    )
                    rawResult.copy(items = staged)
                },
            )
            if (refeed) {
                // Active sources that produced no new items keep their existing
                // unplayed rows instead of being wiped (e.g. cached SERPs that
                // returned the same candidates, or a transient timeout).
                val nonDelivering = SourceWeightPolicy.SOURCES.filter {
                    (targets[it] ?: 0) > 0 && it !in stagedBySource.keys
                }
                // When the menu is creator/subreddit-only for a platform, a
                // 0-result run is an honest empty/deficit (e.g. strict "Only"
                // theme had 0 matches). Never retain old unrelated topic rows
                // in that creator's slot.
                val topicMenuCount = snapshot.profile.menuItems.count {
                    it.kind == com.example.feeder.storage.MenuItemKind.TOPIC
                }
                val creatorOnlySources = if (topicMenuCount == 0) {
                    snapshot.profile.menuItems
                        .filter { it.kind != com.example.feeder.storage.MenuItemKind.TOPIC }
                        .mapNotNull { it.platform?.name }
                        .toSet()
                } else {
                    emptySet()
                }
                val menuEmpty = snapshot.profile.menuItems.isEmpty()
                val revisionChangedNow = menuRevisionChanged()
                val retainedSources = ArrayList<String>()
                for (source in nonDelivering) {
                    if (menuEmpty || revisionChangedNow) {
                        val cleared = try {
                            storage.replaceUnplayedForSources(listOf(source), emptyList())
                        } catch (_: Exception) {
                            0
                        }
                        android.util.Log.i(
                            WORKER_TAG,
                            "Refeed did not retain stale rows for source=$source " +
                                "(menuEmpty=$menuEmpty menuRevisionChanged=$revisionChangedNow cleared=$cleared)",
                        )
                        continue
                    }
                    if (source in creatorOnlySources) {
                        val cleared = try {
                            storage.replaceUnplayedForSources(listOf(source), emptyList())
                        } catch (_: Exception) {
                            0
                        }
                        android.util.Log.i(
                            WORKER_TAG,
                            "Creator-only source=$source produced 0; cleared old unplayed rows=$cleared " +
                                "(honest empty/deficit; no off-theme leak)",
                        )
                        continue
                    }
                    val retained = DiscoveryRefeedPolicy.retainedForNonDelivering(
                        existingRows = existingRows,
                        source = source,
                        target = targets[source] ?: 0,
                    )
                    if (retained.isNotEmpty()) {
                        stagedBySource[source] = retained.toMutableList()
                        retainedSources += source
                    }
                }
                if (retainedSources.isNotEmpty() && !menuRevisionChanged()) {
                    DiscoveryLedger.recordSourceMenuMatches(
                        applicationContext,
                        retainedSources.associateWith { 0.0 },
                    )
                    android.util.Log.i(
                        WORKER_TAG,
                        "Refeed retained existing unplayed rows for non-delivering sources=" +
                            "$retainedSources (${retainedSources.map { it to (stagedBySource[it]?.size ?: 0) }})",
                    )
                }
                if (committedSeenUrls.isNotEmpty() || existingActiveUrls.isNotEmpty()) {
                    runCatching {
                        val recordMap = LinkedHashMap<String, String>(activeSourceByUrl)
                        for ((url, source) in committedSeenBySource) recordMap[url] = source
                        seenUrlStore.recordWithSources(recordMap, now)
                    }
                }
                val stagedCounts = stagedBySource.mapValues { it.value.size }
                val finalDeficits = PoolQuotaPolicy
                    .deficits(stagedCounts, weights)
                    .filterValues { it > 0 }
                if (menuRevisionChanged()) {
                    android.util.Log.i(
                        WORKER_TAG,
                        "Refeed discarded stale result: menu revision changed from " +
                            "$startMenuRevision to ${MenuMutationStore(applicationContext).currentRevision()}",
                    )
                    DiscoveryTelemetry.runFinished()
                    return successData(0, "menu revision changed")
                }
                finishRefeed(finalDeficits)
                recordFinalTelemetry(
                    snapshot = snapshot,
                    fill = fill,
                    targets = targets,
                    baselineCounts = fillCurrent,
                    committedCounts = stagedCounts,
                    committed = true,
                    insertedTotal = insertedTotal,
                    refeed = true,
                )
                DiscoveryTelemetry.runFinished()
                android.util.Log.i(
                    WORKER_TAG,
                    "Refeed finished progressively: staged=$stagedCounts " +
                        "deficits=$finalDeficits inserted=$insertedTotal " +
                        "elapsed=${fill.elapsedMs}ms",
                )
                val data = Data.Builder()
                    .putInt("candidates_added", insertedTotal)
                    .putBoolean("committed", stagedBySource.isNotEmpty())
                    .putBoolean("complete", finalDeficits.isEmpty())
                    .putString(
                        "deficits",
                        finalDeficits.entries.joinToString(",") { "${it.key}=${it.value}" },
                    )
                    .build()
                // Refeed is a bounded progressive update, never a hostage
                // retry loop: deficits become normal background fills.
                PrefetchScheduler.schedule(applicationContext, "after_refeed")
                return Result.success(data)
            }
            if (committedSeenUrls.isNotEmpty() || existingActiveUrls.isNotEmpty()) {
                runCatching {
                    val recordMap = LinkedHashMap<String, String>(activeSourceByUrl)
                    for ((url, source) in committedSeenBySource) recordMap[url] = source
                    seenUrlStore.recordWithSources(recordMap, now)
                }
            }
            if (menuRevisionChanged()) {
                android.util.Log.i(
                    WORKER_TAG,
                    "Fill discarded stale result: menu revision changed from " +
                        "$startMenuRevision to ${MenuMutationStore(applicationContext).currentRevision()}",
                )
                DiscoveryTelemetry.runFinished()
                return successData(0, "menu revision changed")
            }
            val afterCounts = fillCurrent.toMutableMap()
            for ((source, count) in insertedBySource) {
                afterCounts[source] = (afterCounts[source] ?: 0) + count
            }
            val committed = insertedTotal > 0 || fill.complete || fill.balancedPartial
            if (committed) {
                DiscoveryLedger.recordCommit(applicationContext, false)
            }
            android.util.Log.i(
                WORKER_TAG,
                "Fill finished progressively: inserted=$insertedTotal bySource=$insertedBySource " +
                    "after=$afterCounts deficits=${fill.deficits.filterValues { it > 0 }} " +
                    "complete=${fill.complete} balancedPartial=${fill.balancedPartial} " +
                    "elapsed=${fill.elapsedMs}ms",
            )
            val finalDeficits = fill.deficits.filterValues { it > 0 }
            if (finalDeficits.isNotEmpty()) {
                DiscoveryLedger.recordPending(applicationContext, finalDeficits, fill.rounds)
            }
            recordFinalTelemetry(
                snapshot = snapshot,
                fill = fill,
                targets = targets,
                baselineCounts = fillCurrent,
                committedCounts = afterCounts,
                committed = committed,
                insertedTotal = insertedTotal,
                refeed = false,
            )
            DiscoveryTelemetry.runFinished()
            val data = Data.Builder()
                .putInt("candidates_added", insertedTotal)
                .putBoolean("committed", committed)
                .putBoolean("complete", fill.complete)
                .putString(
                    "deficits",
                    finalDeficits.entries.joinToString(",") { "${it.key}=${it.value}" },
                )
                .build()
            // Deficits are persisted as pending and the feed's low-water loop /
            // periodic worker schedule the next fill. Do not schedule a 10 s
            // WorkManager retry storm for persistent login-wall deficits: it
            // competes with foreground Refeed planning and prefetch cycles.
            PrefetchScheduler.schedule(applicationContext, "after_fill")
            return Result.success(data)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            android.util.Log.e(WORKER_TAG, "discovery run failed mode=${if (refeed) "REFEED" else "fill"}", e)
            if (refeedOpen) {
                try {
                    DiscoveryLedger.recordRefeedFinished(
                        applicationContext,
                        DiscoveryLedger.current().pendingDeficits,
                    )
                } catch (_: Exception) {
                    // Best-effort refeed cleanup.
                }
                refeedOpen = false
            }
            DiscoveryTelemetry.runFinished(e.message ?: "discovery failed")
            return Result.failure(
                Data.Builder().putString("error", e.message ?: "discovery failed").build(),
            )
        }
    }

    private fun deviceLowMemory(): Boolean = try {
        val am = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        info?.lowMemory == true
    } catch (_: Exception) {
        false
    }

    private fun prefetchShouldDefer(nowMs: Long = System.currentTimeMillis()): Boolean =
        MemoryPressurePolicy.shouldDeferPrefetch(
            foreground = PrefetchScheduler.appForeground,
            lowMemory = deviceLowMemory(),
            pressureAgeMs = AppMemoryPressure.coordinator.pressureAgeMs(nowMs),
        )

    /**
     * Background prefetch pass: builds the next YouTube/Instagram/TikTok
     * generation into the persisted buffer WITHOUT touching the active pool or
     * query history. Partial results are saved and swapped live with deficits
     * topped up on the next Refeed.
     */
    private suspend fun discoverPrefetch(startToken: Long): Result {
        dispatchedInRun.clear()
        val now = System.currentTimeMillis()
        val startMenuRevision = MenuMutationStore(applicationContext).currentRevision()
        val tombstones = MenuTopicTombstoneStore(applicationContext).load(now)
        fun cancelled(): Boolean =
            !PrefetchScheduler.appForeground ||
                PrefetchScheduler.isCancelled(startToken) ||
                MenuMutationStore(applicationContext).currentRevision() != startMenuRevision
        if (cancelled()) {
            android.util.Log.i(WORKER_TAG, "prefetch skipped: cancelled at start")
            return successData(0, "prefetch cancelled")
        }
        val existing = PrefetchBufferStore.load(applicationContext)
        val extraHistory = if (existing.menuRevision == startMenuRevision) {
            existing.items.flatMap { it.historyEntries }
        } else {
            emptyList()
        }
        val snapshot = loadSnapshot(now, startMenuRevision, tombstones, extraHistory)
        val weights = snapshot.weights
        val targets = PoolQuotaPolicy.targets(weights)
        val prefetchTargets = PrefetchBufferPolicy.targetSlots(weights)
        val capacity = prefetchTargets.values.sum()
        if (prefetchTargets.isEmpty()) {
            android.util.Log.i(WORKER_TAG, "prefetch skipped: no active prefetch sources")
            return successData(0, "prefetch inactive")
        }
        val fingerprint = PrefetchBufferPolicy.fingerprint(
            snapshot.profile, snapshot.settings, weights,
        )
        val existingValid = PrefetchBufferPolicy.isValid(
            existing, startMenuRevision, fingerprint, prefetchTargets, now,
        )
        if (existingValid && PrefetchBufferPolicy.isComplete(existing, prefetchTargets)) {
            android.util.Log.i(
                WORKER_TAG,
                "prefetch skipped: buffer ready items=${existing.items.size}/$capacity " +
                    "revision=$startMenuRevision fingerprint=${fingerprint.take(12)}",
            )
            return successData(0, "prefetch buffer ready")
        }
        if (existing.items.isNotEmpty() && !existingValid) {
            PrefetchBufferStore.clear(applicationContext, "prefetch_stale")
        }
        val stagedBySource = LinkedHashMap<String, MutableList<PrefetchBufferedEntry>>()
        for (source in prefetchTargets.keys) stagedBySource[source] = ArrayList()
        val seedEntries = if (existingValid) existing.items else emptyList()
        for (entry in seedEntries) {
            val source = entry.item.source.trim().uppercase()
            val list = stagedBySource[source] ?: continue
            val target = prefetchTargets[source] ?: 0
            if (list.size < target && !entry.item.played && !entry.item.rejected) list += entry
        }
        val fillCounts = LinkedHashMap<String, Int>()
        for (source in targets.keys) {
            fillCounts[source] = if (source in prefetchTargets) {
                stagedBySource[source]?.size ?: 0
            } else {
                targets[source] ?: 0
            }
        }
        val existingUrls = HashSet<String>()
        runCatching { SeenVideoUrlStore(applicationContext).load(now) }
            .getOrNull()?.let { existingUrls.addAll(it) }
        runCatching { storage.loadCandidates() }
            .getOrNull()?.forEach { existingUrls.add(it.pageUrl) }
        for (entry in stagedBySource.values.flatten()) existingUrls.add(entry.item.pageUrl)
        val pendingEntries = java.util.concurrent.ConcurrentHashMap<String, PrefetchBufferedEntry>()
        val fillStartMs = System.currentTimeMillis()
        android.util.Log.i(
            WORKER_TAG,
            "prefetch start revision=$startMenuRevision fingerprint=${fingerprint.take(12)} " +
                "capacity=$capacity seeded=${seedEntries.size} targets=$prefetchTargets",
        )
        val fill = DiscoveryFillPolicy.fill(
            weights = weights,
            currentCounts = fillCounts,
            totalTarget = PoolQuotaPolicy.TOTAL,
            overallDeadlineMs = 15_000L,
            maxRounds = 2,
            existingUrls = existingUrls,
            minCommitItems = 0,
            nowMs = { System.currentTimeMillis() },
            onRound = { _, _ -> },
            onSourceResult = { result ->
                if (!cancelled()) {
                    val source = result.source.uppercase()
                    val target = prefetchTargets[source] ?: 0
                    if (target > 0) {
                        val list = stagedBySource.getOrPut(source) { ArrayList() }
                        var added = 0
                        for (item in result.items) {
                            if (list.size >= target) break
                            val entry = pendingEntries.remove(item.pageUrl)
                                ?: PrefetchBufferedEntry(item)
                            if (list.none { it.item.pageUrl == entry.item.pageUrl }) {
                                list += entry
                                added++
                            }
                        }
                        if (added > 0) {
                            android.util.Log.i(
                                WORKER_TAG,
                                "prefetch source=$source accepted=$added staged=${list.size}/$target",
                            )
                        }
                    }
                }
            },
            fetch = { source, quota, round ->
                val upper = source.uppercase()
                if (cancelled()) {
                    return@fill FetchResult(
                        source = source,
                        requested = quota,
                        skipReason = "prefetch cancelled",
                    )
                }
                if (prefetchShouldDefer()) {
                    android.util.Log.i(WORKER_TAG, "prefetch source=$upper deferred: memory pressure")
                    return@fill FetchResult(
                        source = source,
                        requested = quota,
                        skipReason = "memory pressure",
                    )
                }
                if (upper !in prefetchTargets) {
                    return@fill FetchResult(
                        source = source,
                        requested = quota,
                        skipReason = "inactive source",
                    )
                }
                val attempted = dispatchedInRun.getOrPut(upper) {
                    java.util.concurrent.ConcurrentHashMap.newKeySet()
                }
                val collector = ArrayList<QueryHistoryEntry>()
                val target = prefetchTargets[upper] ?: targets[upper] ?: quota
                val raw = fetchSource(
                    snapshot = snapshot,
                    source = source,
                    quota = quota,
                    round = round,
                    refeed = true,
                    existingUrls = existingUrls,
                    attemptedQueries = attempted,
                    excludedRedditSubreddits = emptySet(),
                    persistHistory = false,
                    historyCollector = collector,
                    targetQuota = target,
                )
                val menuAliases = menuAliasLookup(snapshot.profile)
                val activeMenuLabels = menuAliases.values.distinct()
                fun menuLabelOf(item: com.example.feeder.storage.FeedItem): String {
                    val key = QueryHistoryCodec.normalizedKey(item.discoveryQuery)
                    val known = raw.menuItemByQuery[key]
                    if (known != null) return menuLabelFromAliases(known, menuAliases)
                    return menuAliasPrefix(item.discoveryQuery, menuAliases)
                }
                fun menuLabelOfQuery(query: String): String {
                    val key = QueryHistoryCodec.normalizedKey(query)
                    val rawLabel = raw.menuItemByQuery[key]
                        ?: return ""
                    return menuLabelFromAliases(rawLabel, menuAliases)
                }
                val fresh = if (cancelled()) {
                    emptyList()
                } else {
                    DiscoveryStagingPolicy.stageBalancedByMenuItem(
                        source = upper,
                        items = raw.items.filter { it.pageUrl !in existingUrls },
                        remainingSlots = quota,
                        menuItems = activeMenuLabels,
                        menuItemOf = ::menuLabelOf,
                        random = Random.Default,
                    )
                }
                val queryItems = raw.queries.mapNotNull { query ->
                    menuLabelOfQuery(query).takeIf { it.isNotBlank() }
                }
                val stagedItems = fresh.mapNotNull { item ->
                    menuLabelOf(item).takeIf { it.isNotBlank() }
                }
                android.util.Log.i(
                    WORKER_TAG,
                    "menu distribution prefetch source=$upper round=$round " +
                        "queryByItem=${queryItems.groupingBy { it }.eachCount()} " +
                        "queryOrder=${queryItems.distinct()} " +
                        "stagedByItem=${stagedItems.groupingBy { it }.eachCount()} " +
                        "stagedOrder=${stagedItems.distinct()} " +
                        "freeQueries=${raw.queries.size - queryItems.size} " +
                        "freeStaged=${fresh.size - stagedItems.size}",
                )
                val entries = fresh.map { item ->
                    PrefetchBufferedEntry(
                        item = item,
                        historyEntries = PrefetchBufferPolicy.matchHistoryForItem(
                            item, upper, collector,
                        ),
                    )
                }
                for (entry in entries) pendingEntries[entry.item.pageUrl] = entry
                raw.copy(items = fresh)
            },
        )
        if (cancelled()) {
            android.util.Log.i(
                WORKER_TAG,
                "prefetch discarded cancelled elapsedMs=${System.currentTimeMillis() - fillStartMs} " +
                    "items=${stagedBySource.values.sumOf { it.size }}",
            )
            return successData(0, "prefetch cancelled")
        }
        val finalEntries = ArrayList<PrefetchBufferedEntry>()
        for (source in PrefetchBufferPolicy.PREFETCH_SOURCES) {
            val target = prefetchTargets[source] ?: 0
            if (target > 0) finalEntries += stagedBySource[source].orEmpty().take(target)
        }
        if (finalEntries.isEmpty()) {
            PrefetchBufferStore.clear(applicationContext, "prefetch_empty")
            android.util.Log.i(
                WORKER_TAG,
                "prefetch finished empty elapsedMs=${System.currentTimeMillis() - fillStartMs}",
            )
            return successData(0, "prefetch empty")
        }
        val savedAt = System.currentTimeMillis()
        val state = PrefetchBufferState(
            menuRevision = startMenuRevision,
            fingerprint = fingerprint,
            builtAtMs = if (existingValid && existing.builtAtMs > 0L) existing.builtAtMs else now,
            updatedAtMs = savedAt,
            expiresAtMs = savedAt + PrefetchBufferPolicy.TTL_MS,
            capacity = capacity,
            items = finalEntries,
        )
        val saved = PrefetchBufferStore.save(applicationContext, state)
        val bySource = finalEntries.groupingBy { it.item.source.trim().uppercase() }.eachCount()
        val historyCount = finalEntries.sumOf { it.historyEntries.size }
        android.util.Log.i(
            WORKER_TAG,
            "prefetch finished saved=$saved revision=$startMenuRevision " +
                "fingerprint=${fingerprint.take(12)} items=${finalEntries.size}/$capacity " +
                "bySource=$bySource history=$historyCount " +
                "deficits=${fill.deficits.filterValues { it > 0 }} " +
                "elapsedMs=${System.currentTimeMillis() - fillStartMs}",
        )
        return Result.success(
            Data.Builder()
                .putInt("candidates_added", finalEntries.size)
                .putBoolean("committed", saved)
                .putBoolean(
                    "complete",
                    PrefetchBufferPolicy.isComplete(state, prefetchTargets),
                )
                .build(),
        )
    }

    private fun recordFinalTelemetry(
        snapshot: RunSnapshot,
        fill: DiscoveryFillPolicy.FillCommit,
        targets: Map<String, Int>,
        baselineCounts: Map<String, Int>,
        committedCounts: Map<String, Int>,
        committed: Boolean,
        insertedTotal: Int,
        refeed: Boolean,
    ) {
        for (source in SourceWeightPolicy.SOURCES) {
            val results = fill.sourceResults[source].orEmpty()
            val last = results.lastOrNull()
            val target = targets[source] ?: 0
            val notAttempted = results.isEmpty() || results.all { result ->
                result.attempted == 0 && result.items.isEmpty() && (
                    result.error == "cooldown" ||
                        result.skipReason == "cooldown" ||
                        result.skipReason == "no deficit" ||
                        result.skipReason == "inactive source"
                    )
            }
            if (!refeed && notAttempted) {
                // Follow-up fill skipped this source (no deficit / cooldown /
                // inactive): preserve the previous completed Refeed stats.
                continue
            }
            val deficit = if (committed) {
                fill.deficits[source] ?: 0
            } else {
                target - (baselineCounts[source] ?: 0) - (fill.itemsBySource[source]?.size ?: 0)
            }.coerceAtLeast(0)
            val inserted = if (committed) committedCounts[source] ?: 0 else 0
            val fetched = results.sumOf { it.attempted }
            val filtered = results.sumOf { it.languageFiltered + it.relevanceFiltered }
            val deduped = results.sumOf { it.deduped }
            val elapsed = results.sumOf { it.elapsedMs }
            val throttled = results.any { it.throttled }
            val error = last?.error
            val skipReason = if (results.isEmpty()) {
                if (target <= 0) "inactive source" else "no deficit"
            } else {
                last?.skipReason
            }
            val histogram = LinkedHashMap<String, Int>()
            for (result in results) {
                for ((lang, count) in result.languageHistogram) {
                    histogram[lang] = (histogram[lang] ?: 0) + count
                }
            }
            val endpointsUsed = results.flatMap { it.endpointsUsed }.distinct()
            val currentCount = when {
                committed -> (committedCounts[source] ?: (target - deficit)).coerceAtLeast(0)
                refeed -> (baselineCounts[source] ?: 0) +
                    (fill.itemsBySource[source]?.size ?: 0)
                else -> (baselineCounts[source] ?: 0).coerceAtLeast(0)
            }
            DiscoveryTelemetry.platformFinished(
                source = source,
                fetched = fetched,
                inserted = inserted,
                filteredOut = filtered,
                languageHistogram = histogram,
                queries = last?.queries.orEmpty(),
                error = if (skipReason != null && error == null) null else error,
                throttled = throttled,
                quota = target,
                current = currentCount,
                deficit = deficit,
                deduped = deduped,
                elapsedMs = elapsed,
                endpointsUsed = endpointsUsed,
                skipReason = skipReason,
                cooldownMs = if (source == "INSTAGRAM") {
                    com.example.feeder.discovery.instagram.InstagramAuthenticatedSource
                        .cooldownRemainingMs()
                } else {
                    0L
                },
            )
            android.util.Log.i(
                WORKER_TAG,
                "quota funnel source=$source target=$target staged=$currentCount " +
                    "deficit=$deficit fetched=$fetched returned=${results.sumOf { it.items.size }} " +
                    "filtered=$filtered deduped=$deduped queries=${results.sumOf { it.queries.size }} " +
                    "error=${error ?: "-"} skip=${skipReason ?: "-"}",
            )
        }
    }

    /** Canonical label + alias lookup for every active menu item (topic, subreddit, creator). */
    private fun menuAliasLookup(
        profile: com.example.feeder.storage.StoredUserProfile,
    ): Map<String, String> {
        val aliases = LinkedHashMap<String, String>()
        for (item in profile.menuItems) {
            val canonical = item.topic.trim().ifBlank { item.targetHandle.trim() }
            if (canonical.isEmpty()) continue
            val canonicalKey = QueryHistoryCodec.normalizedKey(canonical)
            if (canonicalKey.isNotEmpty()) aliases[canonicalKey] = canonical
            val rawKey = QueryHistoryCodec.normalizedKey(item.topic)
            if (rawKey.isNotEmpty()) aliases.putIfAbsent(rawKey, canonical)
            val handleKey = QueryHistoryCodec.normalizedKey(item.targetHandle)
            if (handleKey.isNotEmpty()) aliases.putIfAbsent(handleKey, canonical)
        }
        return aliases
    }

    private fun menuLabelFromAliases(
        raw: String,
        aliases: Map<String, String>,
    ): String {
        val clean = raw.trim().substringBefore(" · ").trim()
        if (clean.isEmpty()) return ""
        val key = QueryHistoryCodec.normalizedKey(clean)
        aliases[key]?.let { return it }
        val rawKey = clean.lowercase()
        return aliases[rawKey] ?: clean
    }

    private fun menuAliasPrefix(
        raw: String,
        aliases: Map<String, String>,
    ): String {
        val clean = raw.trim().substringBefore(" · ").trim()
        if (clean.isEmpty()) return ""
        val key = QueryHistoryCodec.normalizedKey(clean)
        aliases[key]?.let { return it }
        return aliases[clean.lowercase()] ?: ""
    }

    /**
     * One source attempt for one fill round: plan → fetch with deadline →
     * insert-time language + menu relevance filter → health recording.
     */
    private fun persistEngineFunnel(funnel: FunnelTelemetry) {
        runCatching {
            applicationContext.getSharedPreferences("engine_funnels_v2", Context.MODE_PRIVATE)
                .edit()
                .putString(funnel.platform, funnel.toJson())
                .putLong("${funnel.platform}_at", System.currentTimeMillis())
                .apply()
        }
    }

    private fun canonicalEngineKey(item: com.example.feeder.storage.FeedItem): String {
        val source = item.source.uppercase()
        if (source == "REDDIT") return RedditEngine.canonicalDedupeKey(item)
        val raw = item.pageUrl.trim()
        if (raw.isEmpty()) return ""
        if (source == "YOUTUBE") {
            val id = Regex("""(?:[?&]v=|youtu\.be/|/shorts/)([A-Za-z0-9_-]{6,})""").find(raw)?.groupValues?.get(1)
            if (id != null) return "https://www.youtube.com/watch?v=$id"
        }
        if (source == "TIKTOK") {
            TikTokEngine.canonicalTikTokUrl(raw)?.let { return it }
        }
        if (source == "INSTAGRAM") {
            com.example.feeder.discovery.canonicalInstagramUrl(raw)?.let { return it }
        }
        if (source == "X") {
            val status = Regex("""/(?:status|statuses)/(\d+)""").find(raw)?.groupValues?.get(1)
            if (status != null) return "https://x.com/i/status/$status"
        }
        return raw.substringBefore('?').substringBefore('#').trimEnd('/').lowercase()
    }

    private suspend fun fetchXForEngine(
        plan: SourceFetchPlanPolicy.SourceFetchPlan,
        sink: DiscoveryTelemetrySink,
        deadlineAt: Long,
        limit: Int,
        excludedUrls: Set<String>,
    ): XFetchOutcome {
        val now = System.currentTimeMillis()
        val resolver = cooldowns.standaloneEndpoint(
            "X",
            EndpointBudgetPolicy.X_RESOLVER,
            EndpointBudgetPolicy.COOLDOWN_SEARCH,
        )
        val ready = cooldowns.endpoints("X")
            .filter { !it.disabled && now - it.lastUsedAt >= it.cooldownMs }
            .map { it.id }
            .toSet()
            .ifEmpty { EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.toSet() }
        val primary = ready.firstOrNull() ?: EndpointBudgetPolicy.X_BING_NEWS
        val outcome = PlatformFetchers.fetchX(
            limit = limit,
            queries = plan.queries,
            primaryEndpoint = primary,
            readyEndpoints = ready,
            telemetry = sink,
            plan = plan,
            endpointIds = ready.toList(),
            deadlineAtMs = deadlineAt,
            excludedUrls = excludedUrls,
            yieldScores = SurfaceYieldPolicy.scoreAll(DiscoveryLedger.current().surfaceYield),
        )
        if (outcome.endpointStates.isNotEmpty()) {
            for ((endpointId, state) in outcome.endpointStates) {
                cooldowns.recordOutcome("X", endpointId, state)
                DiscoveryLedger.recordSurfaceYield(
                    applicationContext,
                    endpointId,
                    outcome.surfaceItems[endpointId] ?: 0,
                    state,
                )
            }
        } else {
            for ((endpointId, success) in outcome.endpointOutcomes) {
                cooldowns.recordOutcome(
                    "X",
                    endpointId,
                    when {
                        success -> EndpointBudgetPolicy.Outcome.SUCCESS
                        outcome.resolverThrottled -> EndpointBudgetPolicy.Outcome.THROTTLE
                        else -> EndpointBudgetPolicy.Outcome.EMPTY
                    },
                )
            }
        }
        outcome.resolverSuccess?.let { success ->
            cooldowns.recordStandaloneOutcome(
                resolver,
                when {
                    success -> EndpointBudgetPolicy.Outcome.SUCCESS
                    outcome.resolverThrottled -> EndpointBudgetPolicy.Outcome.THROTTLE
                    else -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
                },
            )
        }
        return outcome
    }

    private suspend fun fetchSource(
        snapshot: RunSnapshot,
        source: String,
        quota: Int,
        round: Int,
        refeed: Boolean,
        existingUrls: Set<String>,
        attemptedQueries: MutableSet<String>,
        excludedRedditSubreddits: Set<String>,
        persistHistory: Boolean = true,
        historyCollector: MutableList<QueryHistoryEntry>? = null,
        targetQuota: Int = 0,
    ): FetchResult {
        val sourceUpper = source.uppercase()
        val effectiveTargetQuota = if (targetQuota > 0) targetQuota else quota
        if (quota <= 0) {
            DiscoveryTelemetry.platformSkipped(source)
            return FetchResult(source = source, requested = quota, skipReason = "no deficit")
        }
        val plan = snapshot.enginePlan.platforms[sourceUpper]
        if (plan == null || !plan.hasAnyItems) {
            android.util.Log.i(WORKER_TAG, "$source skipped: no eligible menu items (strict scope)")
            DiscoveryTelemetry.platformSkipped(source)
            return FetchResult(
                source = source,
                requested = quota,
                skipReason = "no eligible menu items",
            )
        }
        val decision = cooldowns.choose(source, ignoreCooldown = refeed)
        if (decision.endpoint == null) {
            DiscoveryTelemetry.platformCooldown(source, decision.waitMs)
            android.util.Log.i(WORKER_TAG, "$source skipped (${decision.reason})")
            return FetchResult(
                source = source,
                requested = quota,
                error = "cooldown",
                skipReason = decision.reason,
            )
        }
        DiscoveryTelemetry.platformRunning(source)
        val sink = RecordingTelemetrySink()
        val start = System.currentTimeMillis()
        val deadlineCap = if (refeed) {
            FetchBudgetPolicy.refeedSourceDeadlineMs(source)
        } else {
            FetchBudgetPolicy.sourceDeadlineMs(source)
        }
        val deadlineAt = start + maxOf(2_000L, deadlineCap - 1_000L)
        val funnel = FunnelBuilder(sourceUpper, round)
        val queryService = snapshot.queryService
        val yieldStore = snapshot.yieldStore ?: SubredditYieldStore(InMemoryEngineKeyValueStore())
        val nowMs = System.currentTimeMillis()
        val random = Random(nowMs xor (round * 7919L))
        val menuItemByQuery = LinkedHashMap<String, String>()
        val dispatchHistory = ArrayList<QueryHistoryEntry>()
        val platformItems = ArrayList<com.example.feeder.storage.FeedItem>()
        val creatorItems = ArrayList<com.example.feeder.storage.FeedItem>()
        val creatorLabels = HashSet<String>()
        val explicitRedditLabels = HashSet<String>()
        val surfaceOutcomes = LinkedHashMap<String, Boolean>()
        val endpointOutcomes = LinkedHashMap<String, EndpointBudgetPolicy.Outcome>()
        var throttled = false
        var fetchError: String? = null
        var dispatchedQueries: List<String> = emptyList()

        // Log the exact scoping contract for this platform (live proof).
        android.util.Log.i(
            WORKER_TAG,
            "ENGINE_SCOPE platform=$sourceUpper round=$round " +
                "generic=${plan.genericItems.map { it.label }.distinct()} " +
                "explicit=${plan.explicitItems.map { "${it.scopeKind}:${it.label}@${it.platform?.name ?: "ALL"}" }} " +
                "quota=${plan.targetQuota} genQuota=${plan.genericQuota} expQuota=${plan.explicitQuota}",
        )

        try {
            if (sourceUpper == "REDDIT") {
                val reddit = RedditEngine(applicationContext, yieldStore).fetch(
                    plan = plan,
                    round = round,
                    limit = quota,
                    hideNsfw = snapshot.settings.hideRedditNsfw,
                    excludedUrls = existingUrls,
                    deadlineAtMs = deadlineAt,
                    funnel = funnel,
                    random = random,
                    excludedSubreddits = excludedRedditSubreddits,
                )
                platformItems += reddit.items
                dispatchedQueries = reddit.queries
                throttled = reddit.throttled
                if (!reddit.error.isNullOrBlank()) fetchError = reddit.error
                for ((backend, ok) in reddit.outcomes) {
                    surfaceOutcomes[backend] = ok
                    val endpointId = when (backend) {
                        "reddit-embed" -> EndpointBudgetPolicy.REDDIT_EMBED
                        "shreddit-webview" -> EndpointBudgetPolicy.REDDIT_SHREDDIT
                        else -> backend
                    }
                    endpointOutcomes[endpointId] = if (ok) {
                        EndpointBudgetPolicy.Outcome.SUCCESS
                    } else {
                        EndpointBudgetPolicy.Outcome.EMPTY
                    }
                }
                for (item in reddit.items) {
                    val label = item.discoveryQuery.ifBlank { plan.genericItems.firstOrNull()?.label.orEmpty() }
                    if (label.isNotBlank()) {
                        menuItemByQuery[QueryHistoryCodec.normalizedKey(label)] = label
                    }
                }
                val explicitItems = plan.explicitItems.filter {
                    it.scopeKind == com.example.feeder.discovery.engine.ScopeKind.SUBREDDIT ||
                        it.scopeKind == com.example.feeder.discovery.engine.ScopeKind.REDDIT_USER
                }
                for (it in explicitItems) {
                    val key = QueryHistoryCodec.normalizedKey(it.label)
                    menuItemByQuery[key] = it.label
                    explicitRedditLabels += it.label.lowercase()
                }
                // Funnel queries for explicit subreddits/users already added by engine.
                for ((topicId, subs) in reddit.discoveredByTopic) {
                    val item = plan.genericItems.firstOrNull { it.id == topicId }
                    if (item != null) {
                        funnel.extra("subs_${item.label.take(16)}", subs.take(8).joinToString(","))
                    }
                }
                android.util.Log.i(
                    WORKER_TAG,
                    "Reddit engine subreddits discovered=${reddit.discoveredByTopic.mapValues { it.value.take(10) }} " +
                        "fetched=${reddit.items.map { com.example.feeder.discovery.RedditNsfwPolicy.subredditOf(it.pageUrl) }.distinct()} " +
                        "items=${reddit.items.size}",
                )
                // Query history entries for Reddit browse provenance. Open
                // discovery rotates via the persisted subreddit deck, not menu
                // query history, so pseudo-topics are not recorded there.
                if (!plan.openDiscovery) {
                    val stamp = System.currentTimeMillis()
                    for (item in plan.genericItems + explicitItems) {
                        val q = if (item.scopeKind == com.example.feeder.discovery.engine.ScopeKind.GENERIC_TOPIC) {
                            item.topic
                        } else item.label
                        if (q.isBlank()) continue
                        dispatchHistory += QueryHistoryEntry(
                            query = q,
                            lastUsedAtMs = stamp,
                            normalizedKey = QueryHistoryCodec.normalizedKey(q),
                            wireQuery = "-",
                            platform = "REDDIT",
                            matchedTopic = item.label,
                            origin = if (item.scopeKind == com.example.feeder.discovery.engine.ScopeKind.GENERIC_TOPIC) "reddit_subreddit" else "reddit_explicit",
                        )
                    }
                }
            } else {
                val searchable = plan.searchableItems
                val creatorPlatform = com.example.feeder.storage.SourcePlatform.entries
                    .firstOrNull { it.name == sourceUpper }
                // Reddit u/user items are strictly handled by RedditEngine's
                // authenticated browseUser path; never route them through
                // CreatorFetcher's subreddit helper.
                val creatorSourceItems = if (creatorPlatform == null ||
                    creatorPlatform == com.example.feeder.storage.SourcePlatform.REDDIT
                ) {
                    emptyList()
                } else {
                    snapshot.profile.menuItems.filter {
                        it.kind == com.example.feeder.storage.MenuItemKind.CREATOR &&
                            it.platform == creatorPlatform
                    }
                }
                val engineQueries: List<EngineQuery> = if (searchable.isNotEmpty() && queryService != null) {
                    val maxQueries = minOf(plan.queryBudget, maxOf(6, quota + 4))
                    queryService.queriesFor(
                        plan = plan,
                        round = round,
                        count = maxQueries,
                        attempted = attemptedQueries.toSet(),
                        formatMix = snapshot.profile.formatMix,
                        languageHints = snapshot.allowedLanguages,
                        random = random,
                    )
                } else emptyList()
                if (engineQueries.isNotEmpty()) {
                    funnel.addQueries(engineQueries.map { it.text })
                    dispatchedQueries = engineQueries.map { it.text }
                    val stamp = System.currentTimeMillis()
                    for (q in engineQueries) {
                        val key = QueryHistoryCodec.normalizedKey(q.text)
                        if (key.isNotEmpty()) {
                            attemptedQueries += key
                            menuItemByQuery[key] = q.menuItemLabel
                        }
                        dispatchHistory += QueryHistoryEntry(
                            query = q.text,
                            lastUsedAtMs = stamp,
                            normalizedKey = key,
                            wireQuery = q.text,
                            platform = sourceUpper,
                            matchedTopic = q.menuItemLabel,
                            origin = if (q.origin == QueryOrigin.SCOPED_TOPIC) "scoped_topic" else "menu",
                        )
                    }
                    queryService?.markDispatched(engineQueries, stamp)
                    when (sourceUpper) {
                        "YOUTUBE" -> {
                            platformItems += EnginePlatformAdapters.fetchYouTube(
                                queries = engineQueries,
                                limit = quota,
                                dials = snapshot.dials,
                                round = round,
                                deadlineAtMs = deadlineAt,
                                telemetry = sink,
                                funnel = funnel,
                            )
                        }
                        "TIKTOK" -> {
                            val tiktok = TikTokEngine().fetch(
                                queries = engineQueries,
                                limit = maxOf(quota * 3, 12).coerceAtMost(30),
                                excludedUrls = existingUrls,
                                deadlineAtMs = deadlineAt,
                                funnel = funnel,
                                round = round,
                            )
                            platformItems += tiktok.items
                            throttled = throttled || tiktok.throttled
                            if (!tiktok.error.isNullOrBlank()) fetchError = tiktok.error
                            for ((name, ok) in tiktok.outcomes) {
                                surfaceOutcomes[name] = ok
                                val endpointId = when (name) {
                                    "tiktok-tag" -> EndpointBudgetPolicy.TIKTOK_TAG
                                    "tiktok-yahoo" -> EndpointBudgetPolicy.TIKTOK_YAHOO_VIDEO
                                    else -> null
                                }
                                if (endpointId != null) {
                                    endpointOutcomes[endpointId] = if (ok) {
                                        EndpointBudgetPolicy.Outcome.SUCCESS
                                    } else EndpointBudgetPolicy.Outcome.EMPTY
                                }
                            }
                        }
                        "INSTAGRAM" -> {
                            platformItems += EnginePlatformAdapters.fetchInstagram(
                                queries = engineQueries,
                                limit = quota,
                                dials = snapshot.dials,
                                round = round,
                                deadlineAtMs = deadlineAt,
                                telemetry = sink,
                                funnel = funnel,
                            )
                        }
                        "X" -> {
                            val planSyn = EnginePlatformAdapters.syntheticPlan(
                                "X", quota, engineQueries, snapshot.dials, round,
                            )
                            val xLimit = minOf(
                                planSyn.overFetchTarget,
                                maxOf(effectiveTargetQuota + 12, effectiveTargetQuota * 4),
                            )
                            val outcome = fetchXForEngine(
                                plan = planSyn,
                                sink = sink,
                                deadlineAt = deadlineAt,
                                limit = xLimit,
                                excludedUrls = existingUrls,
                            )
                            platformItems += outcome.items
                            for ((id, ok) in outcome.endpointOutcomes) surfaceOutcomes[id] = ok
                            for ((id, state) in outcome.endpointStates) endpointOutcomes[id] = state
                            if (outcome.resolverThrottled) throttled = true
                        }
                    }
                }
                // Explicit Creator targets: strictly only this platform, direct fetch.
                if (creatorSourceItems.isNotEmpty() && creatorPlatform != null) {
                    val hasSearch = engineQueries.isNotEmpty()
                    val creatorQuota = if (!hasSearch) {
                        quota
                    } else {
                        plan.explicitQuota.coerceAtLeast(1).coerceAtMost(quota)
                    }
                    for (item in creatorSourceItems) {
                        val target = item.targetHandle.ifBlank { item.topic }
                        funnel.addQuery(target)
                        if (target.isNotBlank()) {
                            menuItemByQuery[QueryHistoryCodec.normalizedKey(target)] = item.topic.ifBlank { target }
                        }
                        creatorLabels += (item.topic.ifBlank { target }).lowercase()
                        creatorLabels += target.lowercase()
                        dispatchHistory += QueryHistoryEntry(
                            query = target,
                            lastUsedAtMs = System.currentTimeMillis(),
                            normalizedKey = QueryHistoryCodec.normalizedKey(target),
                            wireQuery = "-",
                            platform = sourceUpper,
                            matchedTopic = item.topic,
                            origin = "scoped_creator",
                        )
                    }
                    val historyStore = QueryHistoryStore(applicationContext)
                    val summary = CreatorFetcher.fetchForPlatform(
                        platform = creatorPlatform,
                        items = creatorSourceItems,
                        quota = creatorQuota,
                        cutoffEpochMs = snapshot.dials.timeRangeCutoffMs,
                        deadlineAtMs = deadlineAt,
                        telemetry = sink,
                        historyEntries = historyStore.recentEntries(nowMs),
                        nowMs = nowMs,
                    )
                    for (fi in summary.items) {
                        val rawLabel = fi.sourceLabel.substringBefore(" · ").trim()
                        val matched = creatorSourceItems.firstOrNull { it.targetHandle.equals(rawLabel, ignoreCase = true) || it.topic.equals(rawLabel, ignoreCase = true) }
                            ?: creatorSourceItems.firstOrNull { fi.sourceLabel.contains(it.targetHandle.ifBlank { it.topic }, ignoreCase = true) }
                            ?: creatorSourceItems.first()
                        val label = matched.topic.ifBlank { matched.targetHandle }
                        creatorItems += fi.copy(discoveryQuery = label)
                        menuItemByQuery[QueryHistoryCodec.normalizedKey(label)] = label
                    }
                    android.util.Log.i(
                        WORKER_TAG,
                        "$sourceUpper creator targets=${creatorSourceItems.map { "${it.topic}(${it.targetHandle})" }} " +
                            "quota=$creatorQuota items=${creatorItems.size} status=${summary.status}",
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fetchError = error.message ?: "discovery failed"
            android.util.Log.w(WORKER_TAG, "$sourceUpper engine fetch failed", error)
        }

        if (dispatchHistory.isNotEmpty()) {
            if (persistHistory) {
                runCatching { QueryHistoryStore(applicationContext).appendEntries(dispatchHistory) }
            } else {
                historyCollector?.addAll(dispatchHistory)
            }
        }
        // Record endpoint outcomes from telemetry sink + engine.
        for ((id, outcome) in sink.endpointOutcomes) endpointOutcomes[id] = outcome
        if (sink.throttled && !throttled) throttled = true
        for ((id, outcome) in endpointOutcomes) cooldowns.recordOutcome(sourceUpper, id, outcome)

        // Explicit creator/subreddit items are placed first so a URL that
        // also appears in generic query results keeps its explicit creator
        // provenance and is not counted as an unrelated generic item.
        val rawAll = creatorFirstRawItems(creatorItems, platformItems)
        funnel.raw(rawAll.size)
        val allowed = snapshot.allowedLanguages
        val cutoff = snapshot.dials.timeRangeCutoffMs
        val kept = ArrayList<com.example.feeder.storage.FeedItem>()
        val seenKeys = HashSet<String>()
        val histogram = LinkedHashMap<String, Int>()
        var languageFiltered = 0
        var relevanceFiltered = 0
        var dedupedCount = 0
        val effectiveLanguageCache = HashMap<String, String>()
        for (rawItem in rawAll) {
            if (rawItem.pageUrl.isBlank()) continue
            val queryLabel = menuItemByQuery[QueryHistoryCodec.normalizedKey(rawItem.discoveryQuery)]
                ?: rawItem.discoveryQuery.ifBlank { "" }
            val canonical = canonicalEngineKey(rawItem)
            if (rawItem.pageUrl in existingUrls || canonical in existingUrls) {
                funnel.filtered("excluded_url")
                continue
            }
            if (!seenKeys.add(canonical)) {
                dedupedCount++
                funnel.deduped(1)
                continue
            }
            if (cutoff > 0L && rawItem.publishedAt > 0L && rawItem.publishedAt < cutoff) {
                if (sourceUpper == "REDDIT") {
                    android.util.Log.i(WORKER_TAG, "Reddit time-drop publishedAt=${rawItem.publishedAt} cutoff=$cutoff url=${rawItem.pageUrl}")
                }
                funnel.filtered("time")
                continue
            }
            val text = listOf(rawItem.title, rawItem.creator, rawItem.description).joinToString(" ")
            val decision = com.example.feeder.language.LanguagePolicy.evaluate(
                allowed = allowed,
                platformLanguage = rawItem.videoLanguage,
                text = text,
            )
            val effectiveLang = effectiveLanguageCache.getOrPut(rawItem.pageUrl) { decision.effectiveLanguage }
            histogram[effectiveLang] = (histogram[effectiveLang] ?: 0) + 1
            if (!decision.allowed ||
                (allowed.any { it.equals("en", ignoreCase = true) } &&
                    com.example.feeder.graph.EntityQueryGuards.looksNonEnglish(text))
            ) {
                languageFiltered++
                funnel.filtered("language")
                continue
            }
            val isCreator = queryLabel.lowercase() in creatorLabels
            val instagramExactTopic = sourceUpper == "INSTAGRAM" &&
                QueryHistoryCodec.normalizedKey(rawItem.discoveryQuery) ==
                QueryHistoryCodec.normalizedKey(queryLabel)
            if (!isCreator && sourceUpper != "REDDIT" && !instagramExactTopic && queryLabel.isNotBlank()) {
                val strictXMetadata = sourceUpper == "X"
                if ((strictXMetadata ||
                        com.example.feeder.discovery.DiscoveryRelevancePolicy.hasSubstantiveMetadata(rawItem)) &&
                    !com.example.feeder.discovery.DiscoveryRelevancePolicy.matchesMenuTopic(
                        item = rawItem,
                        menuTopic = queryLabel,
                        requireMetadata = strictXMetadata,
                    )
                ) {
                    relevanceFiltered++
                    funnel.filtered("relevance")
                    continue
                }
            }
            if (snapshot.settings.hideAiGenerated &&
                com.example.feeder.discovery.AiContentFilterPolicy.isAiGenerated(rawItem)
            ) {
                funnel.filtered("ai")
                continue
            }
            if (sourceUpper == "REDDIT" && snapshot.settings.hideRedditNsfw) {
                val explicit = queryLabel.lowercase() in explicitRedditLabels
                if (!explicit && com.example.feeder.discovery.RedditNsfwPolicy.isNsfw(rawItem)) {
                    funnel.filtered("nsfw")
                    continue
                }
            }
            kept += rawItem.copy(
                discoveryQuery = rawItem.discoveryQuery.ifBlank { queryLabel },
                videoLanguage = if (rawItem.videoLanguage.isBlank()) effectiveLang else rawItem.videoLanguage,
            )
        }
        val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(0L)
        val telemetry = funnel.build().copy(staged = minOf(kept.size, quota))
        persistEngineFunnel(telemetry)
        android.util.Log.i(WORKER_TAG, telemetry.toLogLine())
        return FetchResult(
            source = source,
            items = kept,
            requested = quota,
            attempted = rawAll.size,
            deduped = dedupedCount,
            languageFiltered = languageFiltered,
            relevanceFiltered = relevanceFiltered,
            surfaceOutcomes = surfaceOutcomes,
            elapsedMs = elapsed,
            error = fetchError ?: sink.error,
            throttled = throttled,
            queries = if (sourceUpper == "REDDIT") {
                (dispatchedQueries + plan.explicitItems.map { it.targetHandle.ifBlank { it.label } }).filter { it.isNotBlank() }
            } else {
                (dispatchedQueries + plan.explicitItems.filter { it.scopeKind == com.example.feeder.discovery.engine.ScopeKind.CREATOR }.map { it.targetHandle.ifBlank { it.label } }).filter { it.isNotBlank() }
            },
            menuItemByQuery = menuItemByQuery,
            languageHistogram = histogram,
            endpointsUsed = endpointOutcomes.keys.toList(),
            endpointOutcomes = endpointOutcomes,
        )
    }

    private fun successData(added: Int, skipped: String): Result {
        return Result.success(
            Data.Builder()
                .putInt("candidates_added", added)
                .putString("skipped", skipped)
                .build(),
        )
    }

    companion object {
        const val WORKER_TAG = "DiscoveryWorker"
        const val MODE_REFEED = "refeed"
        const val MODE_PREFETCH = "prefetch"
        internal const val KEY_MODE_PUBLIC = "mode"
        private const val KEY_REFEED_REQUEST_ID = "refeed_request_id"
        internal fun prefetchConstraints(): androidx.work.Constraints = NETWORK_CONSTRAINTS
        private val RUN_MUTEX = kotlinx.coroutines.sync.Mutex()
        private val REFEED_REQUEST_IDS = java.util.concurrent.atomic.AtomicLong(0L)
        private const val ONE_OFF_NAME = "discovery_one_off"
        private const val PERIODIC_NAME = "discovery_periodic"
        /** How long a fresh run waits for a cancelled predecessor to unwind. */
        private const val RUN_WAIT_MS = 6_000L
        /** Interactive Refeed waits longer so it never pays a restart backoff. */
        private const val REFEED_RUN_WAIT_MS = 12_000L
        private val NETWORK_CONSTRAINTS = androidx.work.Constraints.Builder()
            .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()

        /**
         * True when at least one active platform has an endpoint that is not
         * backing off. The UI uses this before enqueueing an on-demand refill so
         * a drained pool does not churn WorkManager while every source cools.
         */
        fun hasReadySource(
            context: Context,
            activeSources: Set<String> = SourceWeightPolicy.SOURCES.toSet(),
        ): Boolean {
            val active = activeSources.mapTo(HashSet()) { it.uppercase() }
            if (active.isEmpty()) return false
            val cooldowns = PlatformCooldowns(context)
            val now = System.currentTimeMillis()
            return SourceWeightPolicy.SOURCES.any { source ->
                if (source.uppercase() !in active) return@any false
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

        fun enqueue(context: Context) {
            enqueueWith(context, androidx.work.ExistingWorkPolicy.KEEP, refeed = false)
        }

        fun enqueueImmediate(context: Context) {
            enqueueWith(context, androidx.work.ExistingWorkPolicy.REPLACE, refeed = false)
        }

        /**
         * Progressive per-platform Refeed. Cancels any in-flight fill; each
         * healthy source replaces its own unplayed share as soon as it lands.
         */
        fun enqueueRefeed(context: Context): Boolean {
            val now = System.currentTimeMillis()
            val cooldown = RefeedCooldownStore(context)
            if (!cooldown.tryAcquire(now)) {
                val waitMs = cooldown.remainingMs(now)
                android.util.Log.i(
                    WORKER_TAG,
                    "Refeed coalesced: cooldown remainingMs=$waitMs",
                )
                return false
            }
            val requestId = REFEED_REQUEST_IDS.incrementAndGet()
            DiscoveryLedger.init(context)
            DiscoveryLedger.recordRefeedPending(context, emptyMap())
            enqueueWith(
                context,
                androidx.work.ExistingWorkPolicy.REPLACE,
                refeed = true,
                refeedRequestId = requestId,
            )
            return true
        }

        private fun enqueueWith(
            context: Context,
            policy: androidx.work.ExistingWorkPolicy,
            refeed: Boolean,
            refeedRequestId: Long = 0L,
        ) {
            DiscoveryTelemetry.markQueued(context)
            val builder = androidx.work.OneTimeWorkRequestBuilder<DiscoveryWorker>()
                .setConstraints(NETWORK_CONSTRAINTS)
                .setBackoffCriteria(
                    // Bounded, steady retry cadence: interactive Refeed retries
                    // quickly (2 s); background fills keep the 10 s cadence.
                    androidx.work.BackoffPolicy.LINEAR,
                    if (refeed) 2L else 10L,
                    java.util.concurrent.TimeUnit.SECONDS,
                )
                .addTag(WORKER_TAG)
            if (refeed) {
                builder.setInputData(
                    Data.Builder()
                        .putString(KEY_MODE_PUBLIC, MODE_REFEED)
                        .putLong(KEY_REFEED_REQUEST_ID, refeedRequestId)
                        .build(),
                )
            }
            androidx.work.WorkManager.getInstance(context)
                .enqueueUniqueWork(ONE_OFF_NAME, policy, builder.build())
        }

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

/** Creator/subreddit items always precede generic query items so dedupe keeps their explicit provenance. */
internal fun creatorFirstRawItems(
    creatorItems: List<com.example.feeder.storage.FeedItem>,
    platformItems: List<com.example.feeder.storage.FeedItem>,
): List<com.example.feeder.storage.FeedItem> = creatorItems + platformItems
