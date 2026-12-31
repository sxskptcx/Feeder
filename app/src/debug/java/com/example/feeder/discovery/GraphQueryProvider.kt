package com.example.feeder.discovery

import androidx.sqlite.SQLiteException
import com.example.feeder.graph.EntityGraphBatchPlanner
import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityGraphDatabaseHolder
import com.example.feeder.graph.EntityGraphPlanStats
import com.example.feeder.graph.EntityGraphPlannerConfig
import com.example.feeder.graph.EntityGraphQueryBuilder
import com.example.feeder.graph.EntitySamplingPath
import com.example.feeder.graph.GraphQueryCandidate
import com.example.feeder.graph.GraphSamplingProfile
import com.example.feeder.graph.sync.EntityHydrationStatus
import com.example.feeder.menu.BlacklistPolicy
import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale
import kotlin.random.Random

/**
 * Pure mapping between the user's persisted [StoredUserProfile] dials/menu and
 * the graph sampling planner.
 */
object GraphQueryProfilePolicy {
    /**
     * Maps the stored popularity/novelty dials to [GraphSamplingProfile].
     * `formatMix` and `comfortMix` stay in [QueryMixPolicy]/fetch planning;
     * menu item weights order the graph seeds. [noveltyMix] defaults to the
     * profile's persisted value, and [referenceYear] is injectable so tests
     * stay calendar-deterministic.
     */
    fun samplingProfile(
        profile: StoredUserProfile,
        noveltyMix: Double = profile.noveltyMix,
        referenceYear: Int = LocalDate.now().year,
    ): GraphSamplingProfile = GraphSamplingProfile(
        popularityMix = profile.popularityMix,
        noveltyMix = noveltyMix,
        referenceYear = referenceYear,
    )

    /**
     * Active menu TOPIC seeds with blacklist entries excluded (case-insensitive
     * substring match mirrors [QueryMixPolicy]'s blacklist guard). Creators and
     * subreddits are fetched directly and never become graph seed topics.
     */
    fun menuSeedTopics(
        profile: StoredUserProfile,
        blacklist: Collection<String> = emptyList(),
        tombstones: MenuTopicTombstones = MenuTopicTombstones.EMPTY,
    ): List<EntityGraphQueryBuilder.QueryTopicSeed> {
        val blocked = blacklist
            .map { BlacklistPolicy.canonical(it) }
            .filter { it.isNotEmpty() }
        val rows = profile.menuItems.mapNotNull { item ->
            if (item.kind != MenuItemKind.TOPIC) return@mapNotNull null
            val rawTopic = com.example.feeder.graph.EntityTextPolicy.collapseWhitespace(item.topic).trim()
            val topic = com.example.feeder.graph.EntityTextPolicy.collapseWhitespace(MenuPolicy.searchTopic(item)).trim()
            if (topic.isEmpty() || !QueryMixPolicy.isRealQuery(topic)) return@mapNotNull null
            val rawLower = rawTopic.lowercase()
            val lower = topic.lowercase()
            if (blocked.any { lower.contains(it) || rawLower.contains(it) }) {
                return@mapNotNull null
            }
            if (tombstones.matchesTopic(rawTopic) || tombstones.matchesTopic(topic)) {
                return@mapNotNull null
            }
            val weight = if (item.weight.isFinite()) item.weight.coerceIn(0.0, 1.0) else 0.0
            MenuSeedRow(
                topic = topic,
                weight = weight,
                category = item.category.trim(),
                preferredKinds = com.example.feeder.graph.EntityDomainPolicy
                    .preferredKindsFor(item.category),
            )
        }.sortedWith(
            compareByDescending<MenuSeedRow> { it.weight }
                .thenBy { it.topic.lowercase() },
        )
        val out = ArrayList<EntityGraphQueryBuilder.QueryTopicSeed>(rows.size)
        val seen = HashSet<String>()
        for (row in rows) {
            if (!seen.add(row.topic.lowercase())) continue
            out += EntityGraphQueryBuilder.QueryTopicSeed(
                topic = row.topic,
                category = row.category,
                preferredKinds = row.preferredKinds,
            )
        }
        return out
    }

    private data class MenuSeedRow(
        val topic: String,
        val weight: Double,
        val category: String,
        val preferredKinds: List<String>,
    )
}

/**
 * Pure graph batch returned by [GraphQueryProvider]. Holds no SQLite handle so
 * [QueryMixPolicy] remains deterministic and unit-testable; the internal
 * planner session is only used for cooldown persistence after routing.
 */
data class GraphQueryPool(
    val candidates: List<GraphQueryCandidate> = emptyList(),
    val stats: EntityGraphPlanStats? = null,
    val profile: GraphSamplingProfile = GraphSamplingProfile(),
    val seedTopics: List<EntityGraphQueryBuilder.QueryTopicSeed> = emptyList(),
    /** Blank when the graph answered; otherwise `empty`, `seeding`, `missing`, ... */
    val fallbackReason: String = "",
    val elapsedMs: Long = 0L,
    val dbOpenMs: Long = 0L,
    val indexEnsureMs: Long = 0L,
    val nowMs: Long = 0L,
    val historyMs: Long = 0L,
    val bucketCountQueries: Long = 0L,
    val bucketSampleQueries: Long = 0L,
    val bucketCountMs: Long = 0L,
    val bucketSampleMs: Long = 0L,
    val poolBuildMs: Long = 0L,
    val plannerInitMs: Long = 0L,
    val planMatcherMs: Long = 0L,
    val planInitialSampleMs: Long = 0L,
    val planDomainTopupMs: Long = 0L,
    val planStageSelectMs: Long = 0L,
    val planExtraWidenMs: Long = 0L,
    val planAddPoolMs: Long = 0L,
) {
    internal var planner: EntityGraphBatchPlanner? = null

    val seedCount: Int get() = seedTopics.size
    val isFallback: Boolean get() = candidates.isEmpty()
}

/**
 * Thin coordinator over [EntityGraphDatabaseHolder] + [QueryHistoryStore].
 *
 * - Readiness/existence checks never create the database or wait for the seed
 *   importer; while seeding/syncing, missing, empty or throwing a SQLite error
 *   the provider returns an empty pool with a [GraphQueryPool.fallbackReason].
 * - Every SQLite read and history update runs on [Dispatchers.IO].
 * - [CancellationException] always propagates.
 */
class GraphQueryProvider(
    private val openCore: suspend () -> EntityGraphCore?,
    private val isGraphBusy: () -> Boolean = { false },
    private val historyReader: () -> List<QueryHistoryEntry> = { emptyList() },
    private val historyAppender: (Collection<QueryHistoryEntry>) -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val referenceYear: Int = LocalDate.now().year,
    private val config: EntityGraphPlannerConfig = EntityGraphPlannerConfig(),
) {
    constructor(
        holder: EntityGraphDatabaseHolder,
        historyStore: QueryHistoryStore,
        hydrationStatus: () -> EntityHydrationStatus = { EntityHydrationStatus.Idle },
        clock: () -> Long = { System.currentTimeMillis() },
        referenceYear: Int = LocalDate.now().year,
    ) : this(
        openCore = { holder.existingOrNull()?.core },
        isGraphBusy = {
            val status = hydrationStatus()
            status is EntityHydrationStatus.Seeding || status is EntityHydrationStatus.Syncing
        },
        historyReader = { historyStore.recentEntries() },
        historyAppender = { entries -> historyStore.appendEntries(entries) },
        clock = clock,
        referenceYear = referenceYear,
    )

    suspend fun planForProfile(
        profile: StoredUserProfile,
        blacklist: Collection<String> = emptyList(),
        targetCount: Int = QueryMixPolicy.MAX_QUERIES,
        noveltyMix: Double = profile.noveltyMix,
        referenceYear: Int = this.referenceYear,
        nowMs: Long = clock(),
        random: Random = Random.Default,
        tombstones: MenuTopicTombstones = MenuTopicTombstones.EMPTY,
    ): GraphQueryPool = withContext(Dispatchers.IO) {
        val startedNanos = System.nanoTime()
        val samplingProfile = GraphQueryProfilePolicy.samplingProfile(
            profile = profile,
            noveltyMix = noveltyMix,
            referenceYear = referenceYear,
        )
        val seeds = GraphQueryProfilePolicy.menuSeedTopics(profile, blacklist, tombstones)
        fun elapsed(): Long = ((System.nanoTime() - startedNanos).coerceAtLeast(0L) / 1_000_000L)
        fun fallback(
            reason: String,
            dbOpenMs: Long = 0L,
            indexEnsureMs: Long = 0L,
        ): GraphQueryPool = GraphQueryPool(
            profile = samplingProfile,
            seedTopics = seeds,
            fallbackReason = reason,
            elapsedMs = elapsed(),
            dbOpenMs = dbOpenMs,
            indexEnsureMs = indexEnsureMs,
            nowMs = nowMs,
        )

        if (isGraphBusy()) return@withContext fallback("seeding")

        var dbOpenMs = 0L
        var indexEnsureMs = 0L
        val core = try {
            val openStart = System.nanoTime()
            val opened = openCore()
            dbOpenMs = ((System.nanoTime() - openStart).coerceAtLeast(0L) / 1_000_000L)
            if (opened != null) indexEnsureMs = opened.lastIndexEnsureMs
            opened
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SQLiteException) {
            return@withContext fallback("sqlite_error", dbOpenMs, indexEnsureMs)
        } catch (error: Exception) {
            return@withContext fallback(
                "db_error:${error.javaClass.simpleName}",
                dbOpenMs,
                indexEnsureMs,
            )
        }
        if (core == null) return@withContext fallback("missing", dbOpenMs, indexEnsureMs)

        try {
            if (!core.hasEntities()) {
                return@withContext fallback("empty", dbOpenMs, indexEnsureMs)
            }
            val countQ0 = core.bucketCountQueries
            val sampleQ0 = core.bucketSampleQueries
            val countNanos0 = core.bucketCountNanos
            val sampleNanos0 = core.bucketSampleNanos
            val historyStart = System.nanoTime()
            val history = historyReader()
            val historyMs = ((System.nanoTime() - historyStart).coerceAtLeast(0L) / 1_000_000L)
            val initialByQuery = history.associateBy { QueryHistoryCodec.entryKey(it) }
            val plannerInitStart = System.nanoTime()
            val planner = EntityGraphBatchPlanner(
                core = core,
                random = random,
                config = config,
                historyEntries = history,
                historyPersister = { entries ->
                    // Persist only newly emitted/changed records; untouched
                    // legacy entries already live in QueryHistoryStore and any
                    // menu/fallback entries recorded this run must not be clobbered.
                    val changed = entries.filter { entry ->
                        val key = QueryHistoryCodec.entryKey(entry)
                        initialByQuery[key] != entry
                    }
                    if (changed.isNotEmpty()) historyAppender(changed)
                },
            )
            val plannerInitMs = ((System.nanoTime() - plannerInitStart).coerceAtLeast(0L) / 1_000_000L)
            val cappedTarget = targetCount.coerceIn(0, EntityGraphBatchPlanner.MAX_BATCH_QUERIES)
            val result = planner.plan(
                profile = samplingProfile,
                targetCount = cappedTarget,
                topics = seeds,
                nowMs = nowMs,
                random = random,
                tombstones = tombstones,
                reuseWarmBucketCache = true,
            )
            val pool = GraphQueryPool(
                candidates = result.candidates,
                stats = result.stats,
                profile = samplingProfile,
                seedTopics = seeds,
                fallbackReason = if (result.candidates.isEmpty()) "no_candidates" else "",
                elapsedMs = elapsed(),
                dbOpenMs = dbOpenMs,
                indexEnsureMs = indexEnsureMs,
                nowMs = nowMs,
                historyMs = historyMs,
                bucketCountQueries = core.bucketCountQueries - countQ0,
                bucketSampleQueries = core.bucketSampleQueries - sampleQ0,
                bucketCountMs = (core.bucketCountNanos - countNanos0) / 1_000_000L,
                bucketSampleMs = (core.bucketSampleNanos - sampleNanos0) / 1_000_000L,
                poolBuildMs = result.poolBuildMs,
                plannerInitMs = plannerInitMs,
                planMatcherMs = result.matcherMs,
                planInitialSampleMs = result.initialSampleMs,
                planDomainTopupMs = result.domainTopupMs,
                planStageSelectMs = result.stageSelectMs,
                planExtraWidenMs = result.extraWidenMs,
                planAddPoolMs = result.addPoolMs,
            )
            pool.planner = planner
            pool
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SQLiteException) {
            fallback("sqlite_error", dbOpenMs, indexEnsureMs)
        } catch (error: Exception) {
            fallback("plan_error:${error.javaClass.simpleName}", dbOpenMs, indexEnsureMs)
        }
    }


}

/** Concise structured batch summary used for one provenance log line per run. */
data class GraphQuerySummary(
    val graphCount: Int,
    val fallbackCount: Int,
    val menuCount: Int,
    val seedCount: Int,
    val popularityMix: Double,
    val noveltyMix: Double,
    val samplingPathCounts: Map<String, Int>,
    val hopDepthCounts: Map<Int, Int>,
    val distinctDomains: Int,
    val relaxationStepsUsed: List<String>,
    val relaxedEntries: Int,
    val skippedTombstone: Int,
    val skippedCooldown: Int,
    val skippedDedupe: Int,
    val skippedQuota: Int,
    val poolSize: Int,
    val targetCount: Int,
    val elapsedMs: Long,
    val dbOpenMs: Long,
    val indexEnsureMs: Long,
    val fallbackReason: String,
    val historyMs: Long = 0L,
    val bucketCountQueries: Long = 0L,
    val bucketSampleQueries: Long = 0L,
    val bucketCountMs: Long = 0L,
    val bucketSampleMs: Long = 0L,
    val poolBuildMs: Long = 0L,
    val plannerInitMs: Long = 0L,
    val planMatcherMs: Long = 0L,
    val planInitialSampleMs: Long = 0L,
    val planDomainTopupMs: Long = 0L,
    val planStageSelectMs: Long = 0L,
    val planExtraWidenMs: Long = 0L,
    val planAddPoolMs: Long = 0L,
) {
    fun toLogLine(): String {
        val paths = listOf(
            EntitySamplingPath.SEED,
            EntitySamplingPath.HOP1,
            EntitySamplingPath.HOP2,
            EntitySamplingPath.BUCKET_FALLBACK,
        ).joinToString(",") { path -> "$path:${samplingPathCounts[path] ?: 0}" }
        val hops = listOf(0, 1, 2).joinToString(",") { depth ->
            "$depth:${hopDepthCounts[depth] ?: 0}"
        }
        val steps = relaxationStepsUsed.joinToString(",").ifEmpty { "-" }
        val reason = fallbackReason.takeIf { it.isNotBlank() }?.let { " fallbackReason=$it" }.orEmpty()
        return "graph batch graphCount=$graphCount" +
            " fallbackCount=$fallbackCount" +
            " menuCount=$menuCount" +
            " seedCount=$seedCount" +
            " popularityMix=${fmt(popularityMix)}" +
            " noveltyMix=${fmt(noveltyMix)}" +
            " samplingPath=$paths" +
            " hopDepth=$hops" +
            " domains=$distinctDomains" +
            " relaxationStepsUsed=$steps" +
            " relaxedEntries=$relaxedEntries" +
            " skippedTombstone=$skippedTombstone" +
            " skippedCooldown=$skippedCooldown" +
            " skippedDedupe=$skippedDedupe" +
            " skippedQuota=$skippedQuota" +
            " poolSize=$poolSize" +
            " targetCount=$targetCount" +
            " elapsedMs=$elapsedMs" +
            " dbOpenMs=$dbOpenMs" +
            " indexEnsureMs=$indexEnsureMs" +
            " planHistoryMs=$historyMs" +
            " planTotalMs=${(elapsedMs - historyMs).coerceAtLeast(0L)}" +
            " countQ=$bucketCountQueries sampleQ=$bucketSampleQueries" +
            " countMs=$bucketCountMs sampleMs=$bucketSampleMs" +
            " sampleBuildMs=$poolBuildMs" +
            " plannerInitMs=$plannerInitMs planMatcherMs=$planMatcherMs" +
            " planInitialMs=$planInitialSampleMs planDomainMs=$planDomainTopupMs" +
            " planSelectMs=$planStageSelectMs planExtraMs=$planExtraWidenMs" +
            " planAddPoolMs=$planAddPoolMs" +
            reason
    }

    companion object {
        fun from(
            mix: QueryMixPolicy.Mix,
            pool: GraphQueryPool?,
            elapsedMs: Long,
        ): GraphQuerySummary {
            val graphQueries = mix.queries.filter {
                it.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH
            }
            val fallbackQueries = mix.queries.filter {
                it.provenance.source == QueryMixPolicy.QueryProvenance.FALLBACK
            }
            val samplingPaths = LinkedHashMap<String, Int>()
            for (path in listOf(
                EntitySamplingPath.SEED,
                EntitySamplingPath.HOP1,
                EntitySamplingPath.HOP2,
                EntitySamplingPath.BUCKET_FALLBACK,
            )) {
                samplingPaths[path] = graphQueries.count { it.provenance.samplingPath == path }
            }
            val hopDepths = LinkedHashMap<Int, Int>()
            for (depth in 0..2) {
                hopDepths[depth] = graphQueries.count { it.provenance.hopDepth == depth }
            }
            val stats = pool?.stats
            return GraphQuerySummary(
                graphCount = graphQueries.size,
                fallbackCount = fallbackQueries.size,
                menuCount = mix.queries.count { it.reason == QueryMixPolicy.REASON_MENU },
                seedCount = pool?.seedTopics?.size ?: 0,
                popularityMix = round3(pool?.profile?.safePopularityMix ?: 0.5),
                noveltyMix = round3(pool?.profile?.safeNoveltyMix ?: 0.5),
                samplingPathCounts = samplingPaths,
                hopDepthCounts = hopDepths,
                distinctDomains = graphQueries
                    .map { it.provenance.domain }
                    .filter { it.isNotBlank() }
                    .toSet()
                    .size,
                relaxationStepsUsed = stats?.relaxationStepsUsed.orEmpty(),
                relaxedEntries = stats?.relaxedEntries ?: 0,
                skippedTombstone = stats?.skippedTombstone ?: 0,
                skippedCooldown = stats?.skippedCooldown ?: 0,
                skippedDedupe = stats?.skippedDedupe ?: 0,
                skippedQuota = stats?.skippedQuota ?: 0,
                poolSize = stats?.poolSize ?: pool?.candidates?.size ?: 0,
                targetCount = stats?.targetCount ?: 0,
                elapsedMs = elapsedMs.coerceAtLeast(0L),
                dbOpenMs = pool?.dbOpenMs ?: 0L,
                indexEnsureMs = pool?.indexEnsureMs ?: 0L,
                fallbackReason = pool?.fallbackReason.orEmpty(),
                historyMs = pool?.historyMs ?: 0L,
                bucketCountQueries = pool?.bucketCountQueries ?: 0L,
                bucketSampleQueries = pool?.bucketSampleQueries ?: 0L,
                bucketCountMs = pool?.bucketCountMs ?: 0L,
                bucketSampleMs = pool?.bucketSampleMs ?: 0L,
                poolBuildMs = pool?.poolBuildMs ?: 0L,
                plannerInitMs = pool?.plannerInitMs ?: 0L,
                planMatcherMs = pool?.planMatcherMs ?: 0L,
                planInitialSampleMs = pool?.planInitialSampleMs ?: 0L,
                planDomainTopupMs = pool?.planDomainTopupMs ?: 0L,
                planStageSelectMs = pool?.planStageSelectMs ?: 0L,
                planExtraWidenMs = pool?.planExtraWidenMs ?: 0L,
                planAddPoolMs = pool?.planAddPoolMs ?: 0L,
            )
        }

        private fun fmt(value: Double): String =
            String.format(Locale.US, "%.2f", if (value.isFinite()) value.coerceIn(0.0, 1.0) else 0.5)

        private fun round3(value: Double): Double =
            kotlin.math.round(value * 1000.0) / 1000.0
    }
}
