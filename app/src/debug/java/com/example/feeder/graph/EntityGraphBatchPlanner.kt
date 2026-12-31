package com.example.feeder.graph

import com.example.feeder.discovery.MenuTopicTombstones
import com.example.feeder.discovery.QueryHistoryCodec
import com.example.feeder.discovery.QueryHistoryEntry
import com.example.feeder.discovery.QueryMixPolicy
import kotlin.math.ceil
import kotlin.random.Random

/** Diversity domain taxonomy used by quota balancing and diagnostics. */
object GraphDiversityDomains {
    const val GAMES: String = "Games"
    const val MUSIC: String = "Music"
    const val MOVIES_TV: String = "Movies & TV"
    const val ANIME: String = "Anime"
    const val BOOKS: String = "Books"
    const val SPORTS: String = "Sports"
    const val SCIENCE: String = "Science"
    const val TECH: String = "Tech"
    const val HISTORY: String = "History"

    val CORE_EMPTY_MENU_DOMAINS: List<String> = listOf(
        GAMES, MUSIC, MOVIES_TV, ANIME, BOOKS, SPORTS, SCIENCE, TECH, HISTORY,
    )

    val DEFAULT_EMPTY_MENU_WEIGHTS: Map<String, Double> =
        CORE_EMPTY_MENU_DOMAINS.associateWith { 1.0 }

    fun forKind(kind: String): String? = when (kind.trim()) {
        EntityKinds.GAME -> GAMES
        EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM -> MUSIC
        EntityKinds.TV_SHOW, EntityKinds.FILM -> MOVIES_TV
        EntityKinds.ANIME -> ANIME
        EntityKinds.BOOK -> BOOKS
        EntityKinds.TEAM, EntityKinds.ATHLETE -> SPORTS
        EntityKinds.SCIENCE -> SCIENCE
        EntityKinds.TECH -> TECH
        EntityKinds.HISTORY -> HISTORY
        else -> null
    }

    /** Entity kinds sampled for each diversity domain (anime kept separate from film/tv). */
    fun kindsForDomain(domain: String): List<String> = when (domain) {
        GAMES -> listOf(EntityKinds.GAME)
        MUSIC -> listOf(EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM)
        MOVIES_TV -> listOf(EntityKinds.TV_SHOW, EntityKinds.FILM)
        ANIME -> listOf(EntityKinds.ANIME)
        BOOKS -> listOf(EntityKinds.BOOK)
        SPORTS -> listOf(EntityKinds.TEAM, EntityKinds.ATHLETE)
        SCIENCE -> listOf(EntityKinds.SCIENCE)
        TECH -> listOf(EntityKinds.TECH)
        HISTORY -> listOf(EntityKinds.HISTORY)
        else -> emptyList()
    }

    fun normalizeDomain(domain: String): String = when (val clean = domain.trim()) {
        "Gaming", "Games" -> GAMES
        "Music" -> MUSIC
        "Film & TV", "Movies & TV", "Anime" -> if (clean == "Anime") ANIME else MOVIES_TV
        "Books & Words", "Books" -> BOOKS
        "Sports & Movement", "Sports" -> SPORTS
        "Science" -> SCIENCE
        "Tech" -> TECH
        "History" -> HISTORY
        "" -> "General"
        else -> clean
    }

    fun fromCandidate(candidate: GraphQueryCandidate): String =
        forKind(candidate.kind) ?: normalizeDomain(candidate.domain)
}

/** Configurable quotas, cooldowns and batch caps for [EntityGraphBatchPlanner]. */
data class EntityGraphPlannerConfig(
    val cooldown: GraphCooldownConfig = GraphCooldownConfig(),
    val emptyMenuDomainWeights: Map<String, Double> = GraphDiversityDomains.DEFAULT_EMPTY_MENU_WEIGHTS,
    /** Weight for non-core domains in empty-menu mode (core domains use explicit weights). */
    val otherDomainWeight: Double = 0.25,
    /** Exploration weight for adjacent core domains in seeded-menu mode. */
    val seededExplorationDomainWeight: Double = 0.15,
    /** Weight for non-core domains in seeded-menu mode. */
    val seededOtherDomainWeight: Double = 0.10,
    /** Fraction of a seeded batch reserved for non-seed graph/fallback exploration when available. */
    val seededExplorationShare: Double = 0.30,
    val strictMaxDomainShare: Double = 0.22,
    val relaxedMaxDomainShare: Double = 0.40,
    val maxPerTargetEntity: Int = 1,
    val maxPerSeedEntityFraction: Double = 0.35,
    val maxPerMatchedTopicFraction: Double = 0.30,
    val maxPerHeadTokenFraction: Double = 0.10,
    val maxPerHubFraction: Double = 0.08,
    val maxPerSourceFraction: Double = 0.65,
    val maxSuffixShare: Double = 0.20,
    val maxSuffixPerEntity: Int = 1,
    val poolMultiplier: Int = 4,
    val minPoolSize: Int = 240,
    val maxPoolSize: Int = 500,
    /** Minimum unique sampled targets per core domain in empty-menu mode. */
    val emptyMenuMinUniqueTargetsPerDomainFraction: Double = 0.08,
    val maxHistoryEntries: Int = QueryHistoryCodec.MAX_ENTRIES,
)

/** Compact planner diagnostics ready for Phase 3.4 logging and Phase 3.5 benchmarks. */
data class EntityGraphPlanStats(
    val countsByDomain: Map<String, Int>,
    val countsBySamplingPath: Map<String, Int>,
    val skippedCooldown: Int,
    val skippedDedupe: Int,
    val skippedQuota: Int,
    val relaxationStepsUsed: List<String>,
    val poolSize: Int,
    val targetCount: Int,
    /** Exact number of selected candidates that required a relaxed stage. */
    val relaxedEntries: Int = 0,
    /** Candidates rejected by deleted-menu tombstones (never relaxed). */
    val skippedTombstone: Int = 0,
)

data class EntityGraphPlanResult(
    val candidates: List<GraphQueryCandidate>,
    val stats: EntityGraphPlanStats,
) {
    /** Diagnostic timing (body properties: excluded from data-class equality). */
    var poolBuildMs: Long = 0L
    var matcherMs: Long = 0L
    var initialSampleMs: Long = 0L
    var domainTopupMs: Long = 0L
    var stageSelectMs: Long = 0L
    var extraWidenMs: Long = 0L
    var addPoolMs: Long = 0L
}

/**
 * Deterministic batch planner over [EntityGraphSampler] + [EntityGraphQueryBuilder]'s
 * `candidateFilter` hook:
 *  - exact/near-duplicate and entity/topic cooldown via [GraphQueryCooldownMatcher]
 *  - in-batch dedupe + per-target/seed/topic/head-token/hub/source caps
 *  - empty-menu fair domain quotas and seeded-menu menu-aligned + exploration quotas
 *  - soft two-pass relaxation (category cap -> entity/topic cooldown oldest first ->
 *    samplingPath widening to hop2/bucket_fallback) that never relaxes exact in-batch
 *    duplicates, junk/URL/headline guards, noisy-hub exclusions or QueryMixPolicy validators.
 *
 * Call [recordEmitted] after committing selected candidates so subsequent planner runs
 * see the updated cooldown history (not wired into DiscoveryWorker yet).
 */
class EntityGraphBatchPlanner(
    core: EntityGraphCore,
    private val sampler: EntityGraphSampler = EntityGraphSampler(core),
    private val config: EntityGraphPlannerConfig = EntityGraphPlannerConfig(),
    historyEntries: Collection<QueryHistoryEntry> = emptyList(),
    private val historyPersister: ((List<QueryHistoryEntry>) -> Unit)? = null,
) {
    constructor(
        core: EntityGraphCore,
        random: Random,
        config: EntityGraphPlannerConfig = EntityGraphPlannerConfig(),
        historyEntries: Collection<QueryHistoryEntry> = emptyList(),
        historyPersister: ((List<QueryHistoryEntry>) -> Unit)? = null,
    ) : this(
        core = core,
        sampler = EntityGraphSampler(core, random),
        config = config,
        historyEntries = historyEntries,
        historyPersister = historyPersister,
    )

    private val history: ArrayList<QueryHistoryEntry> = ArrayList()

    init {
        history += QueryHistoryCodec.merge(emptyList(), historyEntries)
    }

    fun historySnapshot(): List<QueryHistoryEntry> = history.toList()

    /** Records emitted candidates into cooldown history and optional persistence sink. */
    fun recordEmitted(candidates: Collection<GraphQueryCandidate>, nowMs: Long) {
        if (candidates.isEmpty()) return
        val stamp = nowMs.coerceAtLeast(0L)
        val incoming = candidates.map { candidate ->
            val entityName = normalizeTopicKey(
                candidate.targetEntityName.ifBlank { candidate.matchedTopic },
            )
            QueryHistoryEntry(
                query = candidate.query,
                lastUsedAtMs = stamp,
                seedEntityId = candidate.seedEntityId.coerceAtLeast(0L),
                targetEntityId = candidate.targetEntityId.coerceAtLeast(0L),
                matchedTopic = candidate.matchedTopic,
                domain = candidate.domain,
                normalizedKey = QueryHistoryCodec.normalizedKey(candidate.query),
                wireQuery = candidate.query,
                normalizedEntityName = entityName,
                origin = "graph",
            )
        }
        val merged = QueryHistoryCodec.merge(history, incoming)
            .takeLast(config.maxHistoryEntries.coerceAtLeast(1))
        history.clear()
        history.addAll(merged)
        historyPersister?.invoke(history.toList())
    }

    fun recordEmitted(result: EntityGraphPlanResult, nowMs: Long) =
        recordEmitted(result.candidates, nowMs)

    fun plan(
        profile: GraphSamplingProfile,
        targetCount: Int = 100,
        topics: List<EntityGraphQueryBuilder.QueryTopicSeed> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
        random: Random = Random(0),
        tombstones: MenuTopicTombstones = MenuTopicTombstones.EMPTY,
        reuseWarmBucketCache: Boolean = false,
    ): EntityGraphPlanResult {
        if (targetCount <= 0) {
            return EntityGraphPlanResult(
                candidates = emptyList(),
                stats = EntityGraphPlanStats(
                    countsByDomain = emptyMap(),
                    countsBySamplingPath = emptyMap(),
                    skippedCooldown = 0,
                    skippedDedupe = 0,
                    skippedQuota = 0,
                    relaxationStepsUsed = emptyList(),
                    poolSize = 0,
                    targetCount = 0,
                ),
            )
        }
        val count = targetCount.coerceIn(1, MAX_BATCH_QUERIES)
        sampler.beginSharedCacheSession(reuseWarmBuckets = reuseWarmBucketCache)
        val seeded = topics.isNotEmpty()
        val matcherStartNanos = System.nanoTime()
        val matcher = GraphQueryCooldownMatcher(history, config.cooldown)
        val matcherMs = ((System.nanoTime() - matcherStartNanos).coerceAtLeast(0L) / 1_000_000L)
        val entries = ArrayList<PoolCandidate>()
        val state = SelectionState(count, nowMs, matcher)
        var domainTopupNanos = 0L
        val poolSize = if (seeded) {
            (count * config.poolMultiplier.coerceAtLeast(1))
                .coerceIn(config.minPoolSize.coerceAtLeast(1), config.maxPoolSize.coerceAtLeast(1))
                .coerceIn(1, MAX_BATCH_QUERIES)
        } else {
            (count * 3).coerceIn(200, 320).coerceIn(1, MAX_BATCH_QUERIES)
        }

        var samplerBuildNanos = 0L
        var addPoolNanos = 0L
        fun timedSample(block: () -> List<GraphQueryCandidate>): List<GraphQueryCandidate> {
            val started = System.nanoTime()
            val result = block()
            samplerBuildNanos += (System.nanoTime() - started).coerceAtLeast(0L)
            return result
        }
        fun addPool(raw: List<GraphQueryCandidate>) {
            for (candidate in raw) {
                if (!isBaseValid(candidate)) continue
                if (isTombstoned(candidate, tombstones)) {
                    state.skippedTombstone++
                    continue
                }
                val textKey = QueryTextKey.of(candidate.query)
                val domain = GraphDiversityDomains.fromCandidate(candidate)
                val topicKey = normalizeTopicKey(candidate.matchedTopic)
                val entityNameKey = normalizeTopicKey(
                    candidate.targetEntityName.ifBlank { candidate.matchedTopic },
                )
                entries += PoolCandidate(
                    index = entries.size,
                    candidate = candidate,
                    textKey = textKey,
                    domain = domain,
                    topicKey = topicKey,
                    entityNameKey = entityNameKey,
                )
            }
        }
        fun timedAddPool(block: () -> List<GraphQueryCandidate>) {
            val started = System.nanoTime()
            addPool(timedSample(block))
            addPoolNanos += (System.nanoTime() - started).coerceAtLeast(0L)
        }

        val initialSampleStart = System.nanoTime()
        timedAddPool {
            sampler.buildQueries(
                topics = topics,
                profile = profile,
                maxQueries = poolSize,
                random = random,
                candidateFilter = { candidate -> candidate.query.isNotBlank() },
            )
        }
        val initialSampleMs = ((System.nanoTime() - initialSampleStart).coerceAtLeast(0L) / 1_000_000L)

        // Broad exploration fairness: if the profile's weighted sampling left a core
        // domain under-represented (e.g. obscure-archive low-row tables), sample that
        // domain's kinds inside the same 2D popularity x novelty buckets.
        if (!seeded) {
            val perDomainTarget = maxOf(
                4,
                ceil(count * config.emptyMenuMinUniqueTargetsPerDomainFraction.coerceIn(0.0, 0.5)).toInt() + 2,
            )
            for (domain in GraphDiversityDomains.CORE_EMPTY_MENU_DOMAINS) {
                val kinds = GraphDiversityDomains.kindsForDomain(domain)
                if (kinds.isEmpty()) continue
                val uniqueTargets = entries.asSequence()
                    .filter { it.domain == domain }
                    .map { it.candidate.targetEntityId }
                    .toSet()
                    .size
                val missing = perDomainTarget - uniqueTargets
                if (missing <= 0) continue
                val request = (missing * 2 + 4).coerceIn(8, 160)
                val domainStart = System.nanoTime()
                timedAddPool {
                    sampler.buildQueries(
                        topics = emptyList(),
                        profile = profile,
                        maxQueries = request,
                        random = random,
                        candidateFilter = { candidate -> candidate.query.isNotBlank() },
                        emptyMenuKinds = kinds,
                    )
                }
                domainTopupNanos += (System.nanoTime() - domainStart).coerceAtLeast(0L)
            }
        }

        val domainWeights = buildDomainWeights(seeded, topics, entries)
        val domainOrder = orderedDomains(domainWeights, entries)
        val strictDomainCap = domainCapFor(count, config.strictMaxDomainShare, soft = false)
        val relaxedDomainCap = domainCapFor(count, if (seeded) config.relaxedMaxDomainShare else 0.25, soft = false)
        val strictCaps = computeCaps(count, config, soft = false)
        val softCaps = computeCaps(count, config, soft = true)
        val targetExploration = if (seeded) {
            ceil(count * config.seededExplorationShare.coerceIn(0.0, 1.0)).toInt().coerceIn(0, count)
        } else {
            0
        }

        val stages = listOf(
            StageSpec(name = STRICT_STAGE, configuredDomainCap = strictDomainCap),
            StageSpec(
                name = RELAX_CATEGORY_CAP,
                configuredDomainCap = relaxedDomainCap,
            ),
            StageSpec(
                name = RELAX_SEED_TOPIC_COOLDOWN,
                configuredDomainCap = relaxedDomainCap,
                ignoreSeedTopicCooldown = true,
                sortOldestRelaxable = true,
            ),
            StageSpec(
                name = RELAX_TARGET_ENTITY_COOLDOWN,
                configuredDomainCap = relaxedDomainCap,
                ignoreSeedTopicCooldown = true,
                ignoreTargetEntityCooldown = true,
                sortOldestRelaxable = true,
            ),
            StageSpec(
                name = RELAX_HUB_SOURCE_CAPS,
                configuredDomainCap = null,
                ignoreSeedTopicCooldown = true,
                ignoreTargetEntityCooldown = true,
                sortOldestRelaxable = true,
                softCaps = true,
            ),
        )

        fun runStage(stage: StageSpec, pool: List<PoolCandidate>) {
            if (state.selected.size >= count) return
            state.relaxedStage = stage.name != STRICT_STAGE
            val stageStart = state.selected.size
            val caps = if (stage.softCaps) softCaps else strictCaps
            val domainCap = stage.configuredDomainCap
            // Reserve the seeded exploration slice from non-seed hop/fallback paths first.
            if (seeded && targetExploration > 0 && state.selectedExploration < targetExploration) {
                val deficit = targetExploration - state.selectedExploration
                val phaseMax = minOf(count, state.selected.size + deficit)
                fillStage(
                    stage = stage,
                    stageMaxSelected = phaseMax,
                    allowSeedPath = false,
                    pool = pool,
                    state = state,
                    caps = caps,
                    domainCap = domainCap,
                    domainWeights = domainWeights,
                    domainOrder = domainOrder,
                    allowedPaths = stage.allowedPaths,
                )
            }
            fillStage(
                stage = stage,
                stageMaxSelected = count,
                allowSeedPath = true,
                pool = pool,
                state = state,
                caps = caps,
                domainCap = domainCap,
                domainWeights = domainWeights,
                domainOrder = domainOrder,
                allowedPaths = stage.allowedPaths,
            )
            if (state.selected.size > stageStart && stage.name != STRICT_STAGE) {
                state.relaxationSteps += stage.name
            }
            // Any non-strict stage may widen domain share up to relaxedDomainCap;
            // record the category-cap relaxation honestly when a domain exceeds
            // the strict cap in the selected batch.
            if (stage.name != STRICT_STAGE &&
                state.byDomain.values.any { it > (strictDomainCap ?: Int.MAX_VALUE) } &&
                RELAX_CATEGORY_CAP !in state.relaxationSteps
            ) {
                state.relaxationSteps += RELAX_CATEGORY_CAP
            }
        }

        val stageSelectStart = System.nanoTime()
        for (stage in stages) {
            if (state.selected.size >= count) break
            runStage(stage, entries)
        }
        val stageSelectNanos = (System.nanoTime() - stageSelectStart).coerceAtLeast(0L)

        val extraWidenStart = System.nanoTime()
        // Widening stage: generate additional deterministic fallback-heavy candidates and
        // prefer hop2/bucket_fallback when the first pool could not fill the batch.
        if (state.selected.size < count) {
            val extraPoolSize = (count * 2).coerceIn(120, MAX_BATCH_QUERIES)
            val extraRandom = Random(random.nextInt())
            val extraStart = entries.size
            timedAddPool {
                sampler.buildQueries(
                    topics = topics,
                    profile = profile,
                    maxQueries = extraPoolSize,
                    random = extraRandom,
                    candidateFilter = { candidate -> candidate.query.isNotBlank() },
                )
            }
            val extraPool = if (entries.size > extraStart) entries.subList(extraStart, entries.size).toList() else emptyList()
            if (extraPool.isNotEmpty()) {
                val widenStart = state.selected.size
                val widenStage = StageSpec(
                    name = WIDEN_SAMPLING_PATH,
                    configuredDomainCap = relaxedDomainCap,
                    ignoreSeedTopicCooldown = true,
                    ignoreTargetEntityCooldown = true,
                    sortOldestRelaxable = true,
                    softCaps = true,
                    allowedPaths = setOf(EntitySamplingPath.HOP2, EntitySamplingPath.BUCKET_FALLBACK),
                )
                runStage(widenStage, extraPool)
                if (state.selected.size < count) {
                    // Final soft-cap passes over any path (still keep exact in-batch dedupe,
                    // guards, validators and cooldown/query rules).
                    val remainingStage = StageSpec(
                        name = RELAX_REMAINING_CAPS,
                        configuredDomainCap = relaxedDomainCap,
                        ignoreSeedTopicCooldown = true,
                        ignoreTargetEntityCooldown = true,
                        sortOldestRelaxable = true,
                        softCaps = true,
                    )
                    if (state.selected.size > widenStart) {
                        runStage(remainingStage, extraPool)
                    }
                    if (state.selected.size < count) {
                        runStage(remainingStage, entries)
                    }
                }
            }
        }
        var extraAttempt = 0
        while (state.selected.size < count && extraAttempt < 8) {
            extraAttempt++
            val extraPoolSize2 = (count * 2).coerceIn(120, MAX_BATCH_QUERIES)
            val extraRandom2 = Random(random.nextInt())
            val extraStart2 = entries.size
            sampler.beginSharedCacheSession()
            timedAddPool {
                sampler.buildQueries(
                    topics = topics,
                    profile = profile,
                    maxQueries = extraPoolSize2,
                    random = extraRandom2,
                    candidateFilter = { candidate -> candidate.query.isNotBlank() },
                )
            }
            val extraPool2 = if (entries.size > extraStart2) entries.subList(extraStart2, entries.size).toList() else emptyList()
            if (extraPool2.isNotEmpty()) {
                runStage(
                    StageSpec(
                        name = RELAX_REMAINING_CAPS,
                        configuredDomainCap = strictDomainCap?.let { cap ->
                            if (seeded) maxOf(cap, kotlin.math.ceil(count * 0.30).toInt()) else cap
                        },
                        ignoreSeedTopicCooldown = true,
                        ignoreTargetEntityCooldown = true,
                        sortOldestRelaxable = true,
                        softCaps = true,
                    ),
                    extraPool2,
                )
            }
        }

        val candidates = state.selected.map { it.candidate }
        val relaxedEntries = countRelaxedSelections(state)
        val domainCounts = LinkedHashMap<String, Int>()
        for (domain in domainOrder) {
            val value = state.byDomain[domain] ?: 0
            if (value > 0) domainCounts[domain] = value
        }
        val pathCounts = LinkedHashMap<String, Int>()
        for (path in listOf(
            EntitySamplingPath.SEED,
            EntitySamplingPath.HOP1,
            EntitySamplingPath.HOP2,
            EntitySamplingPath.BUCKET_FALLBACK,
        )) {
            pathCounts[path] = candidates.count { it.samplingPath == path }
        }
        sampler.endSharedCacheSession()
        return EntityGraphPlanResult(
            candidates = candidates,
            stats = EntityGraphPlanStats(
                countsByDomain = domainCounts,
                countsBySamplingPath = pathCounts,
                skippedCooldown = state.skippedCooldown,
                skippedDedupe = state.skippedDedupe,
                skippedQuota = state.skippedQuota,
                relaxationStepsUsed = state.relaxationSteps.toList(),
                poolSize = entries.size,
                targetCount = count,
                relaxedEntries = relaxedEntries,
                skippedTombstone = state.skippedTombstone,
            ),
        ).also {
            it.poolBuildMs = samplerBuildNanos / 1_000_000L
            it.matcherMs = matcherMs
            it.initialSampleMs = initialSampleMs
            it.domainTopupMs = domainTopupNanos / 1_000_000L
            it.stageSelectMs = stageSelectNanos / 1_000_000L
            it.extraWidenMs = ((System.nanoTime() - extraWidenStart).coerceAtLeast(0L) / 1_000_000L)
            it.addPoolMs = addPoolNanos / 1_000_000L
        }
    }

    private fun countRelaxedSelections(state: SelectionState): Int {
        if (state.relaxationSteps.isEmpty()) return 0
        // Selections made after the strict stage are exact relaxed entries.
        // Track by candidate index; strict selections are the first strict count.
        return state.relaxedSelectedCount
    }

    private fun fillStage(
        stage: StageSpec,
        stageMaxSelected: Int,
        allowSeedPath: Boolean,
        pool: List<PoolCandidate>,
        state: SelectionState,
        caps: BatchCaps,
        domainCap: Int?,
        domainWeights: Map<String, Double>,
        domainOrder: List<String>,
        allowedPaths: Set<String>?,
    ) {
        if (state.selected.size >= stageMaxSelected) return
        val queues = LinkedHashMap<String, ArrayDeque<PoolCandidate>>()
        for (entry in pool) {
            if (entry.index in state.selectedIndices) continue
            val candidate = entry.candidate
            if (!allowSeedPath && candidate.samplingPath == EntitySamplingPath.SEED) continue
            if (allowedPaths != null && candidate.samplingPath !in allowedPaths) continue
            queues.getOrPut(entry.domain) { ArrayDeque() }.addLast(entry)
        }
        if (queues.isEmpty()) return

        if (stage.sortOldestRelaxable) {
            val oldestById = HashMap<Int, Long?>()
            for ((_, queue) in queues) {
                for (entry in queue) {
                    oldestById[entry.index] = state.matcher.oldestRelaxableCooldownAt(
                        candidate = entry.candidate,
                        nowMs = state.nowMs,
                        includeTargetEntity = stage.ignoreTargetEntityCooldown,
                        includeSeedAndTopic = stage.ignoreSeedTopicCooldown,
                    )
                }
            }
            for ((_, queue) in queues) {
                val sorted = queue.toMutableList()
                sorted.sortWith(
                    compareBy<PoolCandidate> { oldestById[it.index] != null }
                        .thenBy { oldestById[it.index] ?: Long.MAX_VALUE }
                        .thenBy { pathRank(it.candidate.samplingPath) }
                        .thenBy { it.index },
                )
                queue.clear()
                queue.addAll(sorted)
            }
        } else {
            for ((_, queue) in queues) {
                val sorted = queue.toMutableList()
                sorted.sortWith(
                    compareBy<PoolCandidate> { pathRank(it.candidate.samplingPath) }
                        .thenBy { it.index },
                )
                queue.clear()
                queue.addAll(sorted)
            }
        }

        val orderedDomains = (domainOrder + queues.keys.filter { it !in domainOrder }.sorted())
        while (state.selected.size < stageMaxSelected) {
            var bestDomain: String? = null
            var bestScore = Double.MAX_VALUE
            for (domain in orderedDomains) {
                val queue = queues[domain] ?: continue
                if (queue.isEmpty()) continue
                if (domainCap != null && (state.byDomain[domain] ?: 0) >= domainCap) {
                    state.skippedQuota += queue.size
                    queue.clear()
                    continue
                }
                val weight = effectiveWeight(domain, domainWeights)
                val score = ((state.byDomain[domain] ?: 0) + 1e-6) / weight
                if (score < bestScore - 1e-12) {
                    bestScore = score
                    bestDomain = domain
                }
            }
            val domain = bestDomain ?: break
            val queue = queues.getValue(domain)
            while (queue.isNotEmpty() && state.selected.size < stageMaxSelected) {
                val entry = queue.removeFirst()
                if (entry.index in state.selectedIndices) continue
                val candidate = entry.candidate

                if (state.selectedNormalized.contains(entry.textKey.normalized)) {
                    state.skippedDedupe++
                    continue
                }
                if (entry.entityNameKey.isNotEmpty() &&
                    state.selected.any { it.entityNameKey == entry.entityNameKey }
                ) {
                    // Normalized entity-name gate across different IDs/kinds is
                    // never relaxed by any planner stage.
                    state.skippedDedupe++
                    continue
                }
                val nearDuplicate = state.selected.any { other ->
                    val sameEntity = other.candidate.targetEntityId != 0L &&
                        other.candidate.targetEntityId == candidate.targetEntityId
                    GraphQueryDedupePolicy.isNearDuplicate(entry.textKey, other.textKey, sameEntity)
                }
                if (nearDuplicate) {
                    state.skippedDedupe++
                    continue
                }

                val cooldownHit = state.matcher.match(
                    candidate = candidate,
                    key = entry.textKey,
                    nowMs = state.nowMs,
                    ignoreSeedTopicCooldown = stage.ignoreSeedTopicCooldown,
                    ignoreTargetEntityCooldown = stage.ignoreTargetEntityCooldown,
                )
                if (cooldownHit != null) {
                    state.skippedCooldown++
                    continue
                }

                if (!withinCaps(entry, state, caps, domainCap)) {
                    state.skippedQuota++
                    continue
                }

                state.select(entry)
                break
            }
        }
    }

    private fun withinCaps(
        entry: PoolCandidate,
        state: SelectionState,
        caps: BatchCaps,
        domainCap: Int?,
    ): Boolean {
        val candidate = entry.candidate
        if (domainCap != null && (state.byDomain[entry.domain] ?: 0) >= domainCap) return false
        if (candidate.targetEntityId != 0L &&
            (state.byTarget[candidate.targetEntityId] ?: 0) >= caps.targetEntity
        ) {
            return false
        }
        if (candidate.seedEntityId != 0L &&
            (state.bySeed[candidate.seedEntityId] ?: 0) >= caps.seedEntity
        ) {
            return false
        }
        if (entry.topicKey.isNotEmpty() && (state.byTopic[entry.topicKey] ?: 0) >= caps.matchedTopic) {
            return false
        }
        if (entry.textKey.headToken.isNotEmpty() &&
            (state.byHead[entry.textKey.headToken] ?: 0) >= caps.headToken
        ) {
            return false
        }
        val hubKey = hubKeyOf(candidate)
        if (hubKey != null && (state.byHub[hubKey] ?: 0) >= caps.hub) return false
        val sourceKey = candidate.source.trim().lowercase()
        if (sourceKey.isNotEmpty() && (state.bySource[sourceKey] ?: 0) >= caps.source) return false
        if (candidate.templateId.endsWith("_suffix")) {
            val maxSuffix = kotlin.math.floor(state.targetCount * config.maxSuffixShare.coerceIn(0.0, 1.0)).toInt()
                .coerceAtLeast(1)
            if (state.suffixSelected >= maxSuffix) return false
            if (candidate.targetEntityId != 0L &&
                (state.suffixByEntity[candidate.targetEntityId] ?: 0) >= config.maxSuffixPerEntity
            ) {
                return false
            }
        }
        return true
    }

    private fun computeCaps(count: Int, config: EntityGraphPlannerConfig, soft: Boolean): BatchCaps {
        fun fraction(value: Double, minimum: Int): Int {
            val clean = if (value.isFinite()) value.coerceIn(0.0, 1.0) else 0.0
            return maxOf(minimum, ceil(count * clean).toInt())
        }

        return if (soft) {
            BatchCaps(
                targetEntity = maxOf(2, config.maxPerTargetEntity.coerceAtLeast(1) * 2),
                seedEntity = count.coerceAtLeast(1),
                matchedTopic = count.coerceAtLeast(1),
                headToken = fraction(0.20, 4),
                hub = fraction(0.15, 4),
                source = count.coerceAtLeast(1),
            )
        } else {
            BatchCaps(
                targetEntity = config.maxPerTargetEntity.coerceIn(1, 100),
                seedEntity = fraction(config.maxPerSeedEntityFraction, 2),
                matchedTopic = fraction(config.maxPerMatchedTopicFraction, 2),
                headToken = fraction(config.maxPerHeadTokenFraction, 2),
                hub = fraction(config.maxPerHubFraction, 2),
                source = fraction(config.maxPerSourceFraction, 2),
            )
        }
    }

    private fun domainCapFor(count: Int, share: Double, soft: Boolean): Int? {
        if (soft) return null
        val clean = if (share.isFinite()) share.coerceIn(0.01, 1.0) else 1.0
        return maxOf(1, ceil(count * clean).toInt())
    }

    private fun buildDomainWeights(
        seeded: Boolean,
        topics: List<EntityGraphQueryBuilder.QueryTopicSeed>,
        entries: List<PoolCandidate>,
    ): Map<String, Double> {
        val out = LinkedHashMap<String, Double>()
        if (!seeded) {
            for ((rawDomain, rawWeight) in config.emptyMenuDomainWeights) {
                val domain = GraphDiversityDomains.normalizeDomain(rawDomain)
                val weight = if (rawWeight.isFinite() && rawWeight > 0.0) rawWeight else 0.0
                if (domain.isNotEmpty() && weight > 0.0) {
                    out[domain] = (out[domain] ?: 0.0) + weight
                }
            }
            if (out.isEmpty()) {
                for ((domain, weight) in GraphDiversityDomains.DEFAULT_EMPTY_MENU_WEIGHTS) {
                    out[domain] = weight
                }
            }
            return out
        }

        val menuWeights = LinkedHashMap<String, Double>()
        for (topic in topics) {
            val preferredKinds = topic.preferredKinds.ifEmpty {
                EntityDomainPolicy.preferredKindsFor(topic.category)
            }
            val kindDomains = preferredKinds
                .mapNotNull(GraphDiversityDomains::forKind)
                .distinct()
            val domains = if (kindDomains.isNotEmpty()) {
                kindDomains
            } else {
                entries.asSequence()
                    .filter { it.candidate.matchedTopic.equals(topic.topic.trim(), ignoreCase = true) }
                    .map { it.domain }
                    .distinct()
                    .take(1)
                    .toList()
            }
            if (domains.isNotEmpty()) {
                val each = 1.0 / domains.size
                for (domain in domains) menuWeights[domain] = (menuWeights[domain] ?: 0.0) + each
            }
        }
        if (menuWeights.isEmpty()) {
            entries.groupingBy { it.domain }.eachCount()
                .entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(3)
                .forEach { (domain, _) -> menuWeights[domain] = 1.0 }
        }
        out += menuWeights
        val explorationWeight = if (config.seededExplorationDomainWeight.isFinite() &&
            config.seededExplorationDomainWeight > 0.0
        ) {
            config.seededExplorationDomainWeight
        } else {
            0.0
        }
        if (explorationWeight > 0.0) {
            val otherWeight = if (config.seededOtherDomainWeight.isFinite() &&
                config.seededOtherDomainWeight > 0.0
            ) {
                config.seededOtherDomainWeight
            } else {
                explorationWeight
            }
            for (domain in GraphDiversityDomains.CORE_EMPTY_MENU_DOMAINS) {
                if (domain !in out) out[domain] = explorationWeight
            }
            for (entry in entries) {
                if (entry.domain !in out) out[entry.domain] = otherWeight
            }
        }
        if (out.isEmpty()) {
            for ((domain, weight) in GraphDiversityDomains.DEFAULT_EMPTY_MENU_WEIGHTS) {
                out[domain] = weight
            }
        }
        return out
    }

    private fun orderedDomains(weights: Map<String, Double>, entries: List<PoolCandidate>): List<String> {
        val out = LinkedHashSet<String>()
        out += GraphDiversityDomains.CORE_EMPTY_MENU_DOMAINS
        out += weights.keys
        out += entries.map { it.domain }.distinct().sorted()
        return out.toList()
    }

    private fun effectiveWeight(domain: String, weights: Map<String, Double>): Double {
        val raw = weights[domain] ?: config.otherDomainWeight
        return if (raw.isFinite() && raw > 0.0) raw else 0.0001
    }

    private fun isTombstoned(
        candidate: GraphQueryCandidate,
        tombstones: MenuTopicTombstones,
    ): Boolean {
        if (tombstones.isEmpty) return false
        return tombstones.matchesEntityId(candidate.targetEntityId) ||
            tombstones.matchesEntityId(candidate.seedEntityId) ||
            tombstones.matchesTopic(candidate.matchedTopic) ||
            tombstones.matchesTopic(candidate.targetEntityName) ||
            tombstones.matchesQuery(candidate.query)
    }

    private fun isBaseValid(candidate: GraphQueryCandidate): Boolean {
        val query = candidate.query.trim()
        if (query.isEmpty()) return false
        if (EntityQueryGuards.wordCount(query) !in 2..4) return false
        if (!QueryMixPolicy.isPlausibleQuery(query)) return false
        if (!QueryMixPolicy.isKeywordQuery(query)) return false
        if (EntityQueryGuards.isUrlOrDomain(query)) return false
        if (EntityQueryGuards.looksLikeBareYearOrCode(query)) return false
        if (candidate.source in EntityQueryGuards.RAW_HEADLINE_SOURCES) return false
        if (candidate.viaPredicate in EntityQueryGuards.EXCLUDED_HUB_PREDICATES) return false
        if (!candidate.popularityScore.isFinite() || candidate.popularityScore !in 0.0..1.0) return false
        if (candidate.kind.isBlank() || candidate.domain.isBlank()) return false
        if (candidate.samplingPath !in VALID_SAMPLING_PATHS) return false
        if (query.contains("http") || query.contains("www.") || query.contains(".com") || query.contains(".org")) {
            return false
        }
        return true
    }

    private data class PoolCandidate(
        val index: Int,
        val candidate: GraphQueryCandidate,
        val textKey: QueryTextKey,
        val domain: String,
        val topicKey: String,
        val entityNameKey: String,
    )

    private data class BatchCaps(
        val targetEntity: Int,
        val seedEntity: Int,
        val matchedTopic: Int,
        val headToken: Int,
        val hub: Int,
        val source: Int,
    )

    private data class StageSpec(
        val name: String,
        val configuredDomainCap: Int?,
        val ignoreSeedTopicCooldown: Boolean = false,
        val ignoreTargetEntityCooldown: Boolean = false,
        val sortOldestRelaxable: Boolean = false,
        val softCaps: Boolean = false,
        val allowedPaths: Set<String>? = null,
    )

    private class SelectionState(
        val targetCount: Int,
        val nowMs: Long,
        val matcher: GraphQueryCooldownMatcher,
    ) {
        val selected = ArrayList<PoolCandidate>()
        val selectedIndices = HashSet<Int>()
        val selectedNormalized = HashSet<String>()
        val byTarget = HashMap<Long, Int>()
        val bySeed = HashMap<Long, Int>()
        val byTopic = HashMap<String, Int>()
        val byHead = HashMap<String, Int>()
        val byHub = HashMap<String, Int>()
        val bySource = HashMap<String, Int>()
        val byDomain = HashMap<String, Int>()
        val relaxationSteps = ArrayList<String>()
        var suffixSelected: Int = 0
        val suffixByEntity = HashMap<Long, Int>()
        var selectedExploration: Int = 0
        var skippedCooldown: Int = 0
        var skippedDedupe: Int = 0
        var skippedQuota: Int = 0
        var skippedTombstone: Int = 0
        var relaxedStage: Boolean = false
        var relaxedSelectedCount: Int = 0

        fun select(entry: PoolCandidate) {
            if (relaxedStage) relaxedSelectedCount++
            val candidate = entry.candidate
            if (candidate.templateId.endsWith("_suffix")) {
                suffixSelected++
                if (candidate.targetEntityId != 0L) {
                    suffixByEntity[candidate.targetEntityId] =
                        (suffixByEntity[candidate.targetEntityId] ?: 0) + 1
                }
            }
            selected += entry
            selectedIndices += entry.index
            selectedNormalized += entry.textKey.normalized
            if (candidate.targetEntityId != 0L) {
                byTarget[candidate.targetEntityId] = (byTarget[candidate.targetEntityId] ?: 0) + 1
            }
            if (candidate.seedEntityId != 0L) {
                bySeed[candidate.seedEntityId] = (bySeed[candidate.seedEntityId] ?: 0) + 1
            }
            if (entry.topicKey.isNotEmpty()) {
                byTopic[entry.topicKey] = (byTopic[entry.topicKey] ?: 0) + 1
            }
            if (entry.textKey.headToken.isNotEmpty()) {
                byHead[entry.textKey.headToken] = (byHead[entry.textKey.headToken] ?: 0) + 1
            }
            hubKeyOf(candidate)?.let { byHub[it] = (byHub[it] ?: 0) + 1 }
            val source = candidate.source.trim().lowercase()
            if (source.isNotEmpty()) bySource[source] = (bySource[source] ?: 0) + 1
            byDomain[entry.domain] = (byDomain[entry.domain] ?: 0) + 1
            if (candidate.samplingPath != EntitySamplingPath.SEED) selectedExploration++
        }
    }

    companion object {
        const val MAX_BATCH_QUERIES: Int = 500

        const val STRICT_STAGE: String = "strict"
        const val RELAX_CATEGORY_CAP: String = "relax_category_cap"
        const val RELAX_SEED_TOPIC_COOLDOWN: String = "relax_entity_topic_cooldown_oldest"
        const val RELAX_TARGET_ENTITY_COOLDOWN: String = "relax_target_entity_cooldown_oldest"
        const val RELAX_HUB_SOURCE_CAPS: String = "relax_hub_source_caps"
        const val WIDEN_SAMPLING_PATH: String = "widen_sampling_path_hop2_bucket_fallback"
        const val RELAX_REMAINING_CAPS: String = "relax_remaining_caps"

        private val VALID_SAMPLING_PATHS: Set<String> = setOf(
            EntitySamplingPath.SEED,
            EntitySamplingPath.HOP1,
            EntitySamplingPath.HOP2,
            EntitySamplingPath.BUCKET_FALLBACK,
        )

        private fun normalizeTopicKey(raw: String): String {
            val clean = raw.trim()
            if (clean.isEmpty()) return ""
            return EntityTextPolicy.normalizeName(EntityQueryGuards.stripEditionJunk(clean))
        }

        private fun hubKeyOf(candidate: GraphQueryCandidate): String? {
            val predicate = candidate.viaPredicate.trim().lowercase()
            if (candidate.hubEntityId != 0L) {
                return "${candidate.hubEntityId}|$predicate"
            }
            val hub = candidate.hubName.trim()
            if (hub.isNotEmpty()) {
                return "${EntityTextPolicy.normalizeName(hub)}|$predicate"
            }
            return null
        }

        private fun pathRank(path: String): Int = when (path) {
            EntitySamplingPath.SEED -> 0
            EntitySamplingPath.HOP1 -> 1
            EntitySamplingPath.HOP2 -> 2
            EntitySamplingPath.BUCKET_FALLBACK -> 3
            else -> 4
        }
    }
}
