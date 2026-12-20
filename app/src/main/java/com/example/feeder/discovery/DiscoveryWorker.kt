package com.example.feeder.discovery

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.example.feeder.repository.FeedRepository
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.StoredAppSettings
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

    fun chooseFrom(
        source: String,
        candidates: List<EndpointBudgetPolicy.Endpoint>,
        ignoreCooldown: Boolean = false,
    ): EndpointBudgetPolicy.Decision =
        EndpointBudgetPolicy.choose(
            source,
            candidates,
            System.currentTimeMillis(),
            ignoreCooldown = ignoreCooldown,
        )

    fun hasReadyEndpoint(source: String, ignoreCooldown: Boolean = false): Boolean =
        choose(source, ignoreCooldown).endpoint != null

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

/** Result of a discovery cycle: how many candidates were added per platform. */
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
 * WorkManager worker that maintains the 100-candidate pool with per-source
 * quotas (default 20/20/20/20/20). One run builds the query mix once, computes
 * exact per-source deficits, runs only short sources concurrently with bounded
 * deadlines, trims to quota, repeats only remaining deficits, and commits the
 * staged set atomically. Refeed is a silent transactional generation swap: the
 * old pool and currently playing video remain until the new pool commits.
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

    private data class RunSnapshot(
        val profile: StoredUserProfile,
        val settings: StoredAppSettings,
        val allowedLanguages: List<String>,
        val weights: Map<String, Double>,
        val dials: SourceFetchPlanPolicy.FetchDials,
        val taste: DiscoveryTaste,
        val routes: Map<String, List<QueryMixPolicy.Query>>,
        val queryByText: Map<String, QueryMixPolicy.Query>,
        val seed: Long,
    )

    override suspend fun doWork(): Result {
        DiscoveryTelemetry.init(applicationContext)
        DiscoveryLedger.init(applicationContext)
        val acquired = withTimeoutOrNull(RUN_WAIT_MS) {
            while (true) {
                if (RUN_MUTEX.tryLock()) return@withTimeoutOrNull true
                delay(100)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } == true
        if (!acquired) return Result.retry()
        return try {
            withContext(Dispatchers.IO) {
                discover()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            runCatching { RUN_MUTEX.unlock() }
            DiscoveryTelemetry.stopIfRunning()
        }
    }

    private suspend fun loadSnapshot(now: Long): RunSnapshot {
        val settings = try {
            storage.loadAppSettings()
        } catch (error: Exception) {
            android.util.Log.w(WORKER_TAG, "Settings unavailable; defaults", error)
            StoredAppSettings()
        }
        val profile = try {
            storage.loadUserProfile()
        } catch (error: Exception) {
            android.util.Log.w(WORKER_TAG, "Profile unavailable; defaults", error)
            StoredUserProfile()
        }
        val allowed = settings.allowedLanguages
        val weights = SourceWeightPolicy.sanitize(settings.sourceWeights)
        val active = SourceWeightPolicy.activeSources(weights)
        val aiSeeds = try {
            storage.loadInterests().map { it.topic }
        } catch (error: Exception) {
            emptyList()
        }
        val mix = QueryMixPolicy.mix(
            menu = profile.menuItems.map {
                QueryMixPolicy.MenuSeed(it.topic, it.weight, it.category)
            },
            comfort = profile.comfortMix,
            formatMix = profile.formatMix,
            blacklist = settings.blacklistedTopics,
            aiSeeds = aiSeeds,
            allowedLanguages = allowed,
            popularityMix = profile.popularityMix,
            random = Random(now),
        )
        val ledgerFailures = DiscoveryLedger.current().queryFailures
        val rawRoutes = SourceQueryRouter.route(
            mix.queries,
            weights,
            available = active,
            allowedLanguages = allowed,
        ).routes.also { routes ->
            android.util.Log.d(
                WORKER_TAG,
                "routed queries: mix=${mix.queries.size} " +
                    routes.mapValues { it.value.size },
            )
        }
        // Suppress queries that repeatedly produced zero usable items in
        // earlier rounds; never let suppression empty the whole route slice.
        val routes = rawRoutes.mapValues { (_, list) ->
            val kept = list.filter { query ->
                val key = query.text.trim().lowercase().take(80)
                (ledgerFailures[key] ?: 0) < 2
            }
            kept.ifEmpty { list }
        }
        val taste = try {
            DiscoveryTaste.from(
                profile = profile,
                blacklist = settings.blacklistedTopics,
                eats = storage.loadEatEvents(),
                aiQueries = aiSeeds,
                allowedLanguages = allowed,
            )
        } catch (error: Exception) {
            DiscoveryTaste.EMPTY
        }
        return RunSnapshot(
            profile = profile,
            settings = settings,
            allowedLanguages = allowed,
            weights = weights,
            dials = SourceFetchPlanPolicy.FetchDials(
                formatMix = profile.formatMix,
                popularityMix = profile.popularityMix,
                allowedLanguages = allowed,
            ),
            taste = taste,
            routes = routes,
            queryByText = mix.queries.associateBy { it.text.trim().lowercase() },
            seed = now,
        )
    }

    private suspend fun discover(): Result {
        val now = System.currentTimeMillis()
        // Persisted ledger state keeps retries/process-death restarts in Refeed
        // mode even if a background fill worker was enqueued in parallel.
        val refeed = inputData.getString(KEY_MODE) == MODE_REFEED ||
            DiscoveryLedger.current().refeedPending
        android.util.Log.i(
            WORKER_TAG,
            "worker start mode=${if (refeed) "REFEED" else "fill"} " +
                "input=${inputData.getString(KEY_MODE) ?: "-"}",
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
            val snapshot = loadSnapshot(now)
            DiscoveryTelemetry.runStarted(snapshot.allowedLanguages)
            val existingRows = try {
                storage.loadCandidates()
            } catch (error: Exception) {
                emptyList()
            }
            val existingUrls = existingRows.mapTo(HashSet()) { it.pageUrl }
            val currentCounts = existingRows
                .asSequence()
                .filter { !it.played && !it.rejected }
                .groupingBy { it.source.uppercase() }
                .eachCount()
            val weights = snapshot.weights
            if (weights.values.none { it > 0.0 }) {
                DiscoveryTelemetry.runSkipped("no active sources")
                return successData(0, "no active sources")
            }
            if (!refeed && !PoolQuotaPolicy.needsRefill(currentCounts, weights)) {
                DiscoveryTelemetry.runSkipped("pool balanced at quota")
                return successData(0, "pool balanced at quota")
            }
            val priorStaged = if (refeed) {
                DiscoveryLedger.current().stagedItems
                    .filter { it.source.uppercase() in weights }
                    .filter { !it.played && !it.rejected }
                    .distinctBy { it.pageUrl }
            } else {
                emptyList()
            }
            for (item in priorStaged) existingUrls.add(item.pageUrl)
            val fillCurrent = if (refeed) {
                priorStaged.groupingBy { it.source.uppercase() }.eachCount()
            } else {
                currentCounts
            }
            val targets = PoolQuotaPolicy.targets(weights)
            val initialDeficits = PoolQuotaPolicy.deficits(fillCurrent, weights)
            if (refeed) {
                if (!DiscoveryLedger.current().refeedPending) {
                    DiscoveryLedger.recordRefeedPending(applicationContext, initialDeficits, now)
                } else {
                    DiscoveryLedger.recordStaged(
                        applicationContext,
                        priorStaged,
                        initialDeficits,
                        round = 0,
                        now = now,
                    )
                }
            } else {
                DiscoveryLedger.recordPending(applicationContext, initialDeficits, 0, now)
            }
            if (snapshot.routes.values.all { it.isEmpty() }) {
                DiscoveryTelemetry.runSkipped("no discovery queries available")
                return successData(0, "no discovery queries available")
            }
            android.util.Log.i(
                WORKER_TAG,
                "discovery run: ${if (refeed) "REFEED" else "fill"} " +
                    "current=$currentCounts deficits=$initialDeficits weights=$weights",
            )
            val fill = DiscoveryFillPolicy.fill(
                weights = weights,
                currentCounts = fillCurrent,
                totalTarget = PoolQuotaPolicy.TOTAL,
                overallDeadlineMs = FetchBudgetPolicy.HARD_DEADLINE_MS,
                maxRounds = DiscoveryFillPolicy.DEFAULT_MAX_ROUNDS,
                existingUrls = existingUrls,
                minCommitItems = DiscoveryFillPolicy.DEFAULT_MIN_COMMIT_ITEMS,
                onRound = { round, deficits ->
                    DiscoveryLedger.recordPending(applicationContext, deficits, round)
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
                fetch = { source, quota, round ->
                    fetchSource(snapshot, source, quota, round, refeed, existingUrls)
                },
            )
            val newItems = fill.items
            val mergedStaged = if (refeed) {
                (priorStaged + newItems)
                    .distinctBy { it.pageUrl }
                    .take(targets.values.sum().coerceAtLeast(1))
            } else {
                newItems
            }
            // Refeed accumulates a staged generation across bounded retries
            // until every source quota is met, then swaps atomically (old pool
            // stays playable meanwhile). Normal fills may commit a balanced
            // partial and top up the rest in the background; an empty pool
            // (right after Reset) commits a balanced partial too so the feed
            // becomes usable while deficits top up.
            val oldUnplayed = currentCounts.values.sum()
            val commitEligible = RefeedCommitPolicy.shouldCommit(
                refeed = refeed,
                oldUnplayed = oldUnplayed,
                fillComplete = fill.complete,
                balancedPartial = fill.balancedPartial,
            )
            val itemsToCommit = if (refeed) mergedStaged else newItems
            val committedBySource = itemsToCommit
                .groupingBy { it.source.uppercase() }
                .eachCount()
            var insertedTotal = 0
            var committed = false
            if (commitEligible && itemsToCommit.isNotEmpty()) {
                insertedTotal = if (refeed) {
                    storage.replaceUnplayed(itemsToCommit)
                } else {
                    storage.appendWithNewIds(itemsToCommit)
                }
                committed = true
                DiscoveryLedger.recordCommit(applicationContext, refeed)
                android.util.Log.i(
                    WORKER_TAG,
                    "${if (refeed) "Refeed" else "Fill"} committed $insertedTotal candidates " +
                        "bySource=$committedBySource " +
                        "complete=${fill.complete} balancedPartial=${fill.balancedPartial} " +
                        "elapsed=${fill.elapsedMs}ms",
                )
            } else if (commitEligible) {
                // Complete fill with zero items only possible when already full;
                // still record a clean generation for Refeed bookkeeping.
                committed = true
                DiscoveryLedger.recordCommit(applicationContext, refeed)
            } else {
                android.util.Log.w(
                    WORKER_TAG,
                    "${if (refeed) "Refeed" else "Fill"} incomplete; keeping existing pool. " +
                        "staged=${mergedStaged.size} deficits=${fill.deficits} " +
                        "elapsed=${fill.elapsedMs}ms",
                )
            }
            val finalDeficits = if (committed) {
                fill.deficits.filterValues { it > 0 }
            } else if (refeed) {
                targets.mapValues { (source, target) ->
                    (target - mergedStaged.count { it.source.uppercase() == source })
                        .coerceAtLeast(0)
                }.filterValues { it > 0 }
            } else {
                val afterCounts = fillCurrent.toMutableMap()
                for ((source, count) in newItems.groupingBy { it.source.uppercase() }.eachCount()) {
                    afterCounts[source] = (afterCounts[source] ?: 0) + count
                }
                PoolQuotaPolicy.deficits(afterCounts, weights).filterValues { it > 0 }
            }
            if (!committed && refeed) {
                DiscoveryLedger.recordStaged(
                    applicationContext,
                    mergedStaged,
                    finalDeficits,
                    fill.rounds,
                )
            } else if (finalDeficits.isNotEmpty()) {
                DiscoveryLedger.recordPending(applicationContext, finalDeficits, fill.rounds)
            }
            recordFinalTelemetry(
                snapshot = snapshot,
                fill = fill,
                targets = targets,
                baselineCounts = fillCurrent,
                committedCounts = if (committed) committedBySource else emptyMap(),
                committed = committed,
                insertedTotal = insertedTotal,
                refeed = refeed,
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
            return if (finalDeficits.isNotEmpty()) Result.retry() else Result.success(data)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            DiscoveryTelemetry.runFinished(e.message ?: "discovery failed")
            return Result.failure(
                Data.Builder().putString("error", e.message ?: "discovery failed").build(),
            )
        }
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
                current = when {
                    committed -> (committedCounts[source] ?: (target - deficit)).coerceAtLeast(0)
                    refeed -> (baselineCounts[source] ?: 0) +
                        (fill.itemsBySource[source]?.size ?: 0)
                    else -> (baselineCounts[source] ?: 0).coerceAtLeast(0)
                },
                deficit = deficit,
                deduped = deduped,
                elapsedMs = elapsed,
                endpointsUsed = endpointsUsed,
                skipReason = skipReason,
            )
        }
    }

    /**
     * One source attempt for one fill round: plan → fetch with deadline →
     * insert-time language + menu relevance filter → health recording.
     */
    private suspend fun fetchSource(
        snapshot: RunSnapshot,
        source: String,
        quota: Int,
        round: Int,
        refeed: Boolean,
        existingUrls: Set<String>,
    ): FetchResult {
        if (quota <= 0) {
            DiscoveryTelemetry.platformSkipped(source)
            return FetchResult(source = source, requested = quota, skipReason = "no deficit")
        }
        val sourceEndpoints = cooldowns.endpoints(source)
        val decision = if (source == "TIKTOK") {
            val graph = runCatching { storage.loadTikTokGraph() }.getOrNull()
            if (graph == null || graph.creators.isEmpty()) {
                // Never pick an embed/wayback slot on an empty creator graph.
                val queryEndpoints = sourceEndpoints.filter {
                    it.id == EndpointBudgetPolicy.TIKTOK_BING_VIDEOS ||
                        it.id == "tiktok-tag" ||
                        it.id == "tiktok-websearch"
                }.ifEmpty { sourceEndpoints }
                cooldowns.chooseFrom(source, queryEndpoints, ignoreCooldown = refeed)
            } else {
                // Creator embed polling dominates once the graph has handles
                // (zero search-engine requests); fall back to query surfaces
                // only while both embed slots cool down.
                val embedEndpoints = sourceEndpoints.filter { it.id.startsWith("tiktok-embed") }
                val embedDecision = cooldowns.chooseFrom(
                    source,
                    embedEndpoints,
                    ignoreCooldown = refeed,
                )
                if (embedDecision.endpoint != null) {
                    embedDecision
                } else {
                    cooldowns.choose(source, ignoreCooldown = refeed)
                }
            }
        } else {
            cooldowns.choose(source, ignoreCooldown = refeed)
        }
        val endpoint = decision.endpoint
        if (endpoint == null) {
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
        val plan = SourceFetchPlanPolicy.plan(
            source = source,
            quota = quota,
            queries = snapshot.routes[source].orEmpty(),
            dials = snapshot.dials,
            random = Random(snapshot.seed + source.hashCode() * 31L + round * 17L),
        )
        // Leave a small margin before the fill's hard per-source timeout so
        // fetchers return partial results cleanly instead of being cancelled
        // mid-request and losing everything they already found.
        val deadlineAt = start + maxOf(
            2_000L,
            plan.deadlineMs.coerceAtMost(FetchBudgetPolicy.sourceDeadlineMs(source)) - 1_000L,
        )
        val endpointIds = sourceEndpoints
            .filter { !it.disabled }
            .sortedWith(
                compareBy<EndpointBudgetPolicy.Endpoint> { it.consecutiveFailures }
                    .thenBy { it.lastUsedAt }
                    .thenBy { it.id },
            )
            .map { it.id }
        val localQueriesByText = LinkedHashMap(snapshot.queryByText)
        for (query in plan.queries) {
            localQueriesByText.putIfAbsent(query.text.lowercase(), query)
        }
        var raw: List<FeedItem> = emptyList()
        var fetchError: String? = null
        var throttled = false
        val surfaceOutcomes = LinkedHashMap<String, Boolean>()
        try {
            when (source) {
                "YOUTUBE" -> raw = PlatformFetchers.fetchYouTube(
                    limit = plan.overFetchTarget,
                    taste = snapshot.taste,
                    queries = plan.queries,
                    telemetry = sink,
                    popularityMix = snapshot.dials.popularityMix,
                    plan = plan,
                    endpointIds = endpointIds,
                    deadlineAtMs = deadlineAt,
                )
                "REDDIT" -> raw = PlatformFetchers.fetchReddit(
                    limit = plan.overFetchTarget,
                    taste = snapshot.taste,
                    queries = plan.queries,
                    telemetry = sink,
                    plan = plan,
                    endpointIds = endpointIds,
                    deadlineAtMs = deadlineAt,
                )
                "X" -> {
                    // Resolution is expensive; request only a small margin over
                    // the quota rather than the full generic over-fetch target.
                    val xLimit = minOf(plan.overFetchTarget, plan.quota + 12)
                    val outcome = fetchXWithBudget(
                        plan = plan,
                        snapshot = snapshot,
                        primaryEndpoint = endpoint.id,
                        sink = sink,
                        deadlineAt = deadlineAt,
                        limit = xLimit,
                        excludedUrls = existingUrls,
                    )
                    raw = outcome.items
                    for ((id, ok) in outcome.endpointOutcomes) surfaceOutcomes[id] = ok
                    if (outcome.resolverThrottled) throttled = true
                }
                "INSTAGRAM" -> {
                    val backlogStore = InstagramBacklogStore(applicationContext)
                    raw = PlatformFetchers.fetchInstagram(
                        limit = plan.overFetchTarget,
                        taste = snapshot.taste,
                        queries = plan.queries,
                        telemetry = sink,
                        plan = plan,
                        endpointIds = endpointIds,
                        deadlineAtMs = deadlineAt,
                        backlog = backlogStore.load(),
                    )
                    if (raw.isNotEmpty()) backlogStore.append(raw)
                }
                "TIKTOK" -> raw = fetchTikTokCandidates(
                    limit = plan.overFetchTarget,
                    taste = snapshot.taste,
                    queries = plan.queries,
                    endpointId = endpoint.id,
                    sink = sink,
                    plan = plan,
                    endpointIds = endpointIds,
                    deadlineAtMs = deadlineAt,
                )
                else -> raw = emptyList()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fetchError = error.message ?: "discovery failed"
            android.util.Log.w(WORKER_TAG, "$source fetch failed", error)
        }
        throttled = throttled || sink.throttled
        fetchError = fetchError ?: sink.error

        val kept = ArrayList<FeedItem>()
        val histogram = LinkedHashMap<String, Int>()
        var languageFiltered = 0
        var relevanceFiltered = 0
        val allowed = snapshot.allowedLanguages
        for (item in raw) {
            val detected = languageCache.getOrPut(item.pageUrl) {
                com.example.feeder.language.LanguageDetector.detect(
                    listOfNotNull(item.title, item.creator, item.description)
                        .joinToString(" "),
                )
            }
            histogram[detected] = (histogram[detected] ?: 0) + 1
            if (!com.example.feeder.language.LanguagePolicy.allows(detected, allowed)) {
                languageFiltered++
                continue
            }
            val query = localQueriesByText[item.discoveryQuery.trim().lowercase()]
            if (query != null &&
                query.reason == QueryMixPolicy.REASON_MENU &&
                query.menuItem.isNotBlank() &&
                !DiscoveryRelevancePolicy.matchesMenuTopic(item, query.menuItem)
            ) {
                relevanceFiltered++
                continue
            }
            kept += item.copy(
                videoLanguage = if (item.videoLanguage.isBlank()) detected else item.videoLanguage,
            )
        }
        val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(0L)
        val combinedOutcomes = LinkedHashMap<String, EndpointBudgetPolicy.Outcome>()
        for ((id, outcome) in sink.endpointOutcomes) combinedOutcomes[id] = outcome
        for ((id, ok) in surfaceOutcomes) {
            if (id in combinedOutcomes) continue
            combinedOutcomes[id] = if (ok) {
                EndpointBudgetPolicy.Outcome.SUCCESS
            } else if (throttled) {
                EndpointBudgetPolicy.Outcome.THROTTLE
            } else if (fetchError != null) {
                EndpointBudgetPolicy.Outcome.NETWORK_ERROR
            } else {
                EndpointBudgetPolicy.Outcome.EMPTY
            }
        }
        val result = FetchResult(
            source = source,
            items = kept,
            requested = quota,
            attempted = raw.size,
            languageFiltered = languageFiltered,
            relevanceFiltered = relevanceFiltered,
            surfaceOutcomes = surfaceOutcomes,
            elapsedMs = elapsed,
            error = fetchError,
            throttled = throttled,
            queries = sink.queries,
            languageHistogram = histogram,
            endpointsUsed = combinedOutcomes.keys.toList().ifEmpty { listOf(endpoint.id) },
            endpointOutcomes = combinedOutcomes,
        )
        recordEndpointHealth(source, endpoint.id, result)
        recordQueryYield(result, plan.queries, raw)
        return result
    }

    private fun recordEndpointHealth(source: String, endpointId: String, result: FetchResult) {
        if (result.endpointOutcomes.isNotEmpty()) {
            for ((id, outcome) in result.endpointOutcomes) {
                cooldowns.recordOutcome(source, id, outcome)
            }
            return
        }
        val outcome = when {
            result.items.isNotEmpty() -> EndpointBudgetPolicy.Outcome.SUCCESS
            result.throttled -> EndpointBudgetPolicy.Outcome.THROTTLE
            result.error != null && result.error != "cooldown" ->
                EndpointBudgetPolicy.Outcome.NETWORK_ERROR
            else -> EndpointBudgetPolicy.Outcome.EMPTY
        }
        cooldowns.recordOutcome(source, endpointId, outcome)
    }

    private fun recordQueryYield(
        result: FetchResult,
        planned: List<QueryMixPolicy.Query>,
        raw: List<FeedItem>,
    ) {
        val provenance = raw.mapTo(HashSet()) { it.discoveryQuery.trim().lowercase() }
        for (query in planned) {
            val key = query.text.trim().lowercase()
            val sent = result.queries.any { it.trim().lowercase() == key } ||
                result.queries.isEmpty()
            if (!sent) continue
            val produced = provenance.any { it == key || it.contains(key) }
            DiscoveryLedger.recordQueryOutcome(applicationContext, query.text, produced)
        }
    }

    private suspend fun fetchXWithBudget(
        plan: SourceFetchPlanPolicy.SourceFetchPlan,
        snapshot: RunSnapshot,
        primaryEndpoint: String,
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
            .ifEmpty { setOf(primaryEndpoint) }
        val outcome = PlatformFetchers.fetchX(
            limit = limit,
            taste = snapshot.taste,
            queries = plan.queries,
            primaryEndpoint = primaryEndpoint,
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

    private suspend fun fetchTikTokCandidates(
        limit: Int,
        taste: DiscoveryTaste,
        queries: List<QueryMixPolicy.Query>,
        endpointId: String,
        sink: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        val graph = try {
            storage.loadTikTokGraph()
        } catch (error: Exception) {
            android.util.Log.w(WORKER_TAG, "TikTok graph unavailable", error)
            TikTokSnowballPolicy.Graph()
        }
        val creators = TikTokSnowballPolicy.nextCreators(graph, 2).map { it.handle }
        val embedSlot = endpointId.startsWith("tiktok-embed")
        val waybackSlot = endpointId.startsWith("tiktok-wayback")
        val candidates: List<FeedItem>
        val polledOk: List<String>
        when {
            embedSlot && creators.isNotEmpty() -> {
                val result = PlatformFetchers.fetchTikTokCreatorEmbed(creators, limit, sink)
                candidates = result.items
                polledOk = result.polled
            }
            waybackSlot && creators.isNotEmpty() -> {
                candidates = PlatformFetchers.fetchTikTokWayback(creators.take(1), limit, sink)
                polledOk = emptyList()
            }
            endpointId == EndpointBudgetPolicy.TIKTOK_BING_VIDEOS -> {
                candidates = PlatformFetchers.fetchTikTokBing(
                    limit,
                    queries,
                    sink,
                    plan = plan,
                    deadlineAtMs = deadlineAtMs,
                )
                polledOk = emptyList()
            }
            endpointId == "tiktok-tag" && queries.isNotEmpty() -> {
                val tagItems = PlatformFetchers.fetchTikTokTagEmbed(
                    tags = queries.map { it.text }.take(4),
                    limit = limit,
                    telemetry = sink,
                    deadlineAtMs = deadlineAtMs,
                )
                candidates = if (tagItems.isNotEmpty()) {
                    tagItems
                } else {
                    PlatformFetchers.fetchTikTok(
                        limit,
                        taste,
                        queries,
                        sink,
                        plan = plan,
                        endpointIds = endpointIds,
                        deadlineAtMs = deadlineAtMs,
                    )
                }
                polledOk = emptyList()
            }
            else -> {
                candidates = PlatformFetchers.fetchTikTok(
                    limit,
                    taste,
                    queries,
                    sink,
                    plan = plan,
                    endpointIds = endpointIds,
                    deadlineAtMs = deadlineAtMs,
                )
                polledOk = emptyList()
            }
        }
        try {
            val tiktokItems = candidates.filter {
                TikTokSnowballPolicy.creatorOf(it.pageUrl) != null
            }
            val handles = tiktokItems.mapNotNull { TikTokSnowballPolicy.creatorOf(it.pageUrl) }
            val tags = tiktokItems.flatMap { TikTokSnowballPolicy.tagsIn(it.title) }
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
        const val MODE_REFILL = "refill"
        const val MODE_REFEED = "refeed"
        private const val KEY_MODE = "mode"
        private val RUN_MUTEX = kotlinx.coroutines.sync.Mutex()
        private const val ONE_OFF_NAME = "discovery_one_off"
        private const val PERIODIC_NAME = "discovery_periodic"
        /** How long a fresh run waits for a cancelled predecessor to unwind. */
        private const val RUN_WAIT_MS = 3_000L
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
         * Silent transactional Refeed generation swap. Cancels any in-flight
         * fill; the old pool stays visible/playable until the new pool commits.
         */
        fun enqueueRefeed(context: Context) {
            DiscoveryLedger.init(context)
            DiscoveryLedger.recordRefeedPending(context, emptyMap())
            enqueueWith(context, androidx.work.ExistingWorkPolicy.REPLACE, refeed = true)
        }

        private fun enqueueWith(
            context: Context,
            policy: androidx.work.ExistingWorkPolicy,
            refeed: Boolean,
        ) {
            DiscoveryTelemetry.markQueued(context)
            val builder = androidx.work.OneTimeWorkRequestBuilder<DiscoveryWorker>()
                .setConstraints(NETWORK_CONSTRAINTS)
                .setBackoffCriteria(
                    // Bounded, steady retry cadence so staged Refeed deficits
                    // converge in tens of seconds instead of exponential minutes.
                    androidx.work.BackoffPolicy.LINEAR,
                    10,
                    java.util.concurrent.TimeUnit.SECONDS,
                )
                .addTag(WORKER_TAG)
            if (refeed) {
                builder.setInputData(Data.Builder().putString(KEY_MODE, MODE_REFEED).build())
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
