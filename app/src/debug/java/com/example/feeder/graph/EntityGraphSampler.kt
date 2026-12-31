package com.example.feeder.graph

import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.TopicSuffixPolicy
import kotlin.random.Random

/** Injectable 2D sampling dials plus the calendar anchor used for novelty buckets. */
data class GraphSamplingProfile(
    val popularityMix: Double = 0.5,
    val noveltyMix: Double = 0.5,
    /** Injectable so tests stay deterministic across calendar years. */
    val referenceYear: Int = java.time.LocalDate.now().year,
) {
    val safePopularityMix: Double
        get() = if (popularityMix.isFinite()) popularityMix.coerceIn(0.0, 1.0) else 0.5

    val safeNoveltyMix: Double
        get() = if (noveltyMix.isFinite()) noveltyMix.coerceIn(0.0, 1.0) else 0.5

    val safeReferenceYear: Int
        get() = referenceYear.coerceIn(1000, 9999)
}

/** Named popularity tiers over the seed's log-scaled `popularity_score`. */
object PopularityTierPolicy {
    const val OBSCURE: String = "OBSCURE"
    const val MID: String = "MID"
    const val MAINSTREAM: String = "MAINSTREAM"

    /** Seed distribution: 55.99% obscure `<0.25`, 31.52% mid, 12.48% mainstream `>=0.55`. */
    const val OBSCURE_UPPER_BOUND: Double = 0.25
    const val MAINSTREAM_LOWER_BOUND: Double = 0.55

    val ALL_TIERS: List<String> = listOf(OBSCURE, MID, MAINSTREAM)

    data class Bounds(
        val min: Double,
        val max: Double,
        val maxInclusive: Boolean,
    )

    fun classify(popularity: Double): String = when {
        !popularity.isFinite() || popularity < OBSCURE_UPPER_BOUND -> OBSCURE
        popularity < MAINSTREAM_LOWER_BOUND -> MID
        else -> MAINSTREAM
    }

    fun bounds(tier: String): Bounds = when (tier) {
        OBSCURE -> Bounds(0.0, OBSCURE_UPPER_BOUND, maxInclusive = false)
        MID -> Bounds(OBSCURE_UPPER_BOUND, MAINSTREAM_LOWER_BOUND, maxInclusive = false)
        else -> Bounds(MAINSTREAM_LOWER_BOUND, 1.0, maxInclusive = true)
    }

    /** Deterministic widening order starting with [tier]. */
    fun widenOrder(tier: String, popularityMix: Double): List<String> = when (tier) {
        OBSCURE -> listOf(OBSCURE, MID, MAINSTREAM)
        MAINSTREAM -> listOf(MAINSTREAM, MID, OBSCURE)
        else -> if (popularityMix < 0.5) {
            listOf(MID, OBSCURE, MAINSTREAM)
        } else {
            listOf(MID, MAINSTREAM, OBSCURE)
        }
    }

    /**
     * Smoothly blended tier probabilities: 0.0 strongly favors obscure long-tail,
     * 0.5 matches the natural seed mix, and 1.0 strongly favors mainstream hits
     * (never 100%, so the sampler keeps some variety).
     */
    fun weights(popularityMix: Double): LinkedHashMap<String, Double> {
        val low = linkedMapOf(OBSCURE to 0.90, MID to 0.09, MAINSTREAM to 0.01)
        val balanced = linkedMapOf(OBSCURE to 0.56, MID to 0.32, MAINSTREAM to 0.12)
        val high = linkedMapOf(OBSCURE to 0.02, MID to 0.18, MAINSTREAM to 0.80)
        val mix = if (popularityMix.isFinite()) popularityMix.coerceIn(0.0, 1.0) else 0.5
        val out = LinkedHashMap<String, Double>(ALL_TIERS.size)
        for (tier in ALL_TIERS) {
            out[tier] = if (mix <= 0.5) {
                blend(low.getValue(tier), balanced.getValue(tier), smoothStep(mix / 0.5))
            } else {
                blend(balanced.getValue(tier), high.getValue(tier), smoothStep((mix - 0.5) / 0.5))
            }
        }
        return out
    }
}

/** Named release-year novelty buckets relative to an injected reference year. */
enum class NoveltyTier(val id: String) {
    ARCHIVE("ARCHIVE"),
    MODERN("MODERN"),
    FRESH("FRESH"),
    UPCOMING("UPCOMING"),
    EVERGREEN("EVERGREEN"),
    FAR_FUTURE("FAR_FUTURE"),
    ;

    companion object {
        fun fromId(id: String): NoveltyTier? = entries.firstOrNull { it.id == id }
    }
}

object NoveltyTierPolicy {
    /** `release_year <= referenceYear - 10`. */
    const val ARCHIVE_MIN_AGE_YEARS: Int = 10

    /** `referenceYear - 9 .. referenceYear - 2`. */
    const val MODERN_MIN_AGE_YEARS: Int = 2

    /** `referenceYear - 1 .. referenceYear + 1`. */
    const val FRESH_YEARS_BACK: Int = 1

    /** `referenceYear + 1 .. referenceYear + 2`; anything above is a far-future placeholder. */
    const val UPCOMING_YEARS_FORWARD: Int = 2

    val SAMPLABLE_TIERS: List<NoveltyTier> = listOf(
        NoveltyTier.ARCHIVE,
        NoveltyTier.MODERN,
        NoveltyTier.FRESH,
        NoveltyTier.UPCOMING,
        NoveltyTier.EVERGREEN,
    )

    data class YearRange(
        val minYear: Int? = null,
        val maxYear: Int? = null,
        val requireNull: Boolean = false,
    )

    private val STATUS_REGEX = Regex("\"status\"\\s*:\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val UPCOMING_STATUSES: Set<String> = setOf(
        "upcoming",
        "not_yet_released",
        "releasing",
        "in development",
        "coming soon",
        "tba",
        "to be determined",
    )
    private val UPCOMING_TAGS: Set<String> = setOf(
        "upcoming",
        "coming soon",
        "coming_soon",
        "not yet released",
        "tba",
        "releasing",
    )

    private val upcomingCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun hasUpcomingSignal(entity: EntityRecord): Boolean {
        val key = entity.source + '\u001f' + entity.name + '\u001f' +
            entity.releaseYear + '\u001f' + entity.extra.hashCode() + '\u001f' +
            entity.tags.hashCode()
        upcomingCache[key]?.let { return it }
        val status = STATUS_REGEX.find(entity.extra)?.groupValues?.getOrNull(1)
            ?.trim()
            ?.lowercase()
        val result = if (status != null && status in UPCOMING_STATUSES) {
            true
        } else {
            entity.tags.any { raw ->
                val tag = raw.trim().lowercase()
                tag in UPCOMING_TAGS || tag.contains("upcoming") || tag.contains("coming soon")
            }
        }
        if (upcomingCache.size < 60_000) upcomingCache.putIfAbsent(key, result)
        return result
    }

    fun classify(entity: EntityRecord, referenceYear: Int): NoveltyTier =
        classify(entity.releaseYear, hasUpcomingSignal(entity), referenceYear)

    /**
     * Non-overlapping classification. A `referenceYear + 1` title with an upcoming
     * status/tag is UPCOMING; plain next-year titles stay FRESH. `release_year > ref + 2`
     * is FAR_FUTURE and never sampled as FRESH/UPCOMING.
     */
    fun classify(
        releaseYear: Int?,
        hasUpcomingSignal: Boolean,
        referenceYear: Int,
    ): NoveltyTier {
        if (releaseYear == null) return NoveltyTier.EVERGREEN
        if (releaseYear > referenceYear + UPCOMING_YEARS_FORWARD) return NoveltyTier.FAR_FUTURE
        if (releaseYear >= referenceYear + 1) {
            return if (releaseYear == referenceYear + 1 && !hasUpcomingSignal) {
                NoveltyTier.FRESH
            } else {
                NoveltyTier.UPCOMING
            }
        }
        if (releaseYear >= referenceYear - FRESH_YEARS_BACK) return NoveltyTier.FRESH
        if (releaseYear >= referenceYear - (ARCHIVE_MIN_AGE_YEARS - 1)) return NoveltyTier.MODERN
        return NoveltyTier.ARCHIVE
    }

    fun yearRange(tier: NoveltyTier, referenceYear: Int): YearRange? = when (tier) {
        NoveltyTier.ARCHIVE -> YearRange(maxYear = referenceYear - ARCHIVE_MIN_AGE_YEARS)
        NoveltyTier.MODERN -> YearRange(
            minYear = referenceYear - (ARCHIVE_MIN_AGE_YEARS - 1),
            maxYear = referenceYear - MODERN_MIN_AGE_YEARS,
        )
        NoveltyTier.FRESH -> YearRange(
            minYear = referenceYear - FRESH_YEARS_BACK,
            maxYear = referenceYear + 1,
        )
        NoveltyTier.UPCOMING -> YearRange(
            minYear = referenceYear + 1,
            maxYear = referenceYear + UPCOMING_YEARS_FORWARD,
        )
        NoveltyTier.EVERGREEN -> YearRange(requireNull = true)
        NoveltyTier.FAR_FUTURE -> null
    }

    /** Deterministic widening order starting with [tier]; includes all samplable buckets. */
    fun widenOrder(tier: NoveltyTier, noveltyMix: Double): List<NoveltyTier> {
        val out = ArrayList<NoveltyTier>(SAMPLABLE_TIERS.size)
        fun add(next: NoveltyTier) {
            if (next in SAMPLABLE_TIERS && next !in out) out += next
        }
        add(tier)
        when (tier) {
            NoveltyTier.ARCHIVE -> {
                add(NoveltyTier.MODERN)
                add(NoveltyTier.FRESH)
                add(NoveltyTier.UPCOMING)
                add(NoveltyTier.EVERGREEN)
            }
            NoveltyTier.MODERN -> {
                if (noveltyMix < 0.5) {
                    add(NoveltyTier.ARCHIVE)
                    add(NoveltyTier.EVERGREEN)
                    add(NoveltyTier.FRESH)
                    add(NoveltyTier.UPCOMING)
                } else {
                    add(NoveltyTier.FRESH)
                    add(NoveltyTier.UPCOMING)
                    add(NoveltyTier.EVERGREEN)
                    add(NoveltyTier.ARCHIVE)
                }
            }
            NoveltyTier.FRESH -> {
                if (noveltyMix >= 0.5) {
                    add(NoveltyTier.UPCOMING)
                    add(NoveltyTier.MODERN)
                    add(NoveltyTier.EVERGREEN)
                    add(NoveltyTier.ARCHIVE)
                } else {
                    add(NoveltyTier.MODERN)
                    add(NoveltyTier.ARCHIVE)
                    add(NoveltyTier.EVERGREEN)
                    add(NoveltyTier.UPCOMING)
                }
            }
            NoveltyTier.UPCOMING -> {
                add(NoveltyTier.FRESH)
                add(NoveltyTier.MODERN)
                add(NoveltyTier.EVERGREEN)
                add(NoveltyTier.ARCHIVE)
            }
            NoveltyTier.EVERGREEN, NoveltyTier.FAR_FUTURE -> {
                if (noveltyMix <= 0.5) {
                    add(NoveltyTier.MODERN)
                    add(NoveltyTier.ARCHIVE)
                    add(NoveltyTier.FRESH)
                    add(NoveltyTier.UPCOMING)
                } else {
                    add(NoveltyTier.FRESH)
                    add(NoveltyTier.UPCOMING)
                    add(NoveltyTier.MODERN)
                    add(NoveltyTier.ARCHIVE)
                }
            }
        }
        for (fallback in SAMPLABLE_TIERS) add(fallback)
        return out
    }

    /**
     * Smooth novelty distribution. Null-year EVERGREEN is usable at balanced 0.5 (~28%)
     * and sharply demoted at both extremes (~2-4%).
     */
    fun weights(noveltyMix: Double): LinkedHashMap<NoveltyTier, Double> {
        val low = linkedMapOf(
            NoveltyTier.ARCHIVE to 0.88,
            NoveltyTier.MODERN to 0.08,
            NoveltyTier.FRESH to 0.00,
            NoveltyTier.UPCOMING to 0.00,
            NoveltyTier.EVERGREEN to 0.04,
        )
        val balanced = linkedMapOf(
            NoveltyTier.ARCHIVE to 0.36,
            NoveltyTier.MODERN to 0.20,
            NoveltyTier.FRESH to 0.11,
            NoveltyTier.UPCOMING to 0.05,
            NoveltyTier.EVERGREEN to 0.28,
        )
        val high = linkedMapOf(
            NoveltyTier.ARCHIVE to 0.00,
            NoveltyTier.MODERN to 0.04,
            NoveltyTier.FRESH to 0.60,
            NoveltyTier.UPCOMING to 0.34,
            NoveltyTier.EVERGREEN to 0.02,
        )
        val mix = if (noveltyMix.isFinite()) noveltyMix.coerceIn(0.0, 1.0) else 0.5
        val out = LinkedHashMap<NoveltyTier, Double>(SAMPLABLE_TIERS.size)
        for (tier in SAMPLABLE_TIERS) {
            out[tier] = if (mix <= 0.5) {
                blend(low.getValue(tier), balanced.getValue(tier), smoothStep(mix / 0.5))
            } else {
                blend(balanced.getValue(tier), high.getValue(tier), smoothStep((mix - 0.5) / 0.5))
            }
        }
        return out
    }
}

/** Novelty suffix ordering: preferred words are only ever selected from TopicSuffixPolicy's allowed list. */
object NoveltySuffixPolicy {
    private val PREFERRED: Map<NoveltyTier, List<String>> = mapOf(
        NoveltyTier.ARCHIVE to listOf(
            "retro", "history", "essay", "documentary", "archive", "review", "analysis",
            "deep dive", "timeline", "story", "explained", "breakdown", "behind the scenes",
        ),
        NoveltyTier.MODERN to listOf(
            "review", "analysis", "breakdown", "gameplay", "trailer", "clips", "deep dive",
            "behind the scenes", "explained",
        ),
        NoveltyTier.FRESH to listOf(
            "trailer", "preview", "gameplay", "review", "first look", "new", "demo", "clips",
            "reaction", "launch", "tips", "walkthrough", "live", "performance",
        ),
        NoveltyTier.UPCOMING to listOf(
            "trailer", "preview", "gameplay", "review", "first look", "theory", "news", "clips",
            "reaction", "demo", "lore", "launch", "walkthrough",
        ),
        NoveltyTier.EVERGREEN to listOf(
            "review", "analysis", "documentary", "explained", "history", "deep dive", "tips",
            "guide", "breakdown", "story", "behind the scenes", "discussion",
        ),
        NoveltyTier.FAR_FUTURE to listOf("trailer", "preview", "review", "news"),
    )

    fun preferredSuffixes(tier: NoveltyTier): List<String> = PREFERRED[tier].orEmpty()

    /** All returned suffixes are category-valid for [topic]; preferred ones come first. */
    fun orderedSuffixes(
        domain: String,
        topic: String,
        tier: NoveltyTier,
        random: Random,
    ): List<String> {
        val allowed = TopicSuffixPolicy.suffixesFor(domain, topic)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .filter { TopicSuffixPolicy.isSuffixAllowed(domain, topic, it) }
        if (allowed.isEmpty()) return emptyList()
        val preferred = PREFERRED[tier].orEmpty().filter { it in allowed }
        val rest = allowed.filter { it !in preferred }.shuffled(random)
        return preferred + rest
    }
}

object EntitySamplingPath {
    const val SEED: String = "seed"
    const val HOP1: String = "hop1"
    const val HOP2: String = "hop2"
    const val BUCKET_FALLBACK: String = "bucket_fallback"
}

/**
 * 2D graph sampler over [EntityGraphCore] + [EntityGraphQueryBuilder]:
 * `popularityMix` (obscure <-> mainstream) x `noveltyMix` (archive <-> fresh/upcoming).
 *
 * Graph seed/hub/sibling targets are bucket-matched first. For sparse seeds (e.g. Inmost),
 * each requested bucket widens novelty one step, then popularity one step, then falls back
 * to indexed same-kind/same-domain bucket sampling guarded by `EntityQueryGuards`.
 * Every emitted query is validated by `QueryMixPolicy` and passes `candidateFilter`.
 */
class EntityGraphSampler(
    private val core: EntityGraphCore,
    private val builder: EntityGraphQueryBuilder = EntityGraphQueryBuilder(core),
    private val random: Random = Random(0),
) {
    private class SharedBucketCache {
        val counts = HashMap<BucketPoolKey, Long>()
        val batches = HashMap<BucketPoolKey, MutableList<EntityRecord>>()
        val exhausted = HashSet<BucketPoolKey>()
        val novelty = HashMap<Long, NoveltyTier>()
    }

    private val sharedBuckets = SharedBucketCache()

    @Volatile private var sharedCacheSession: Boolean = false

    /** Clears per-plan SQLite bucket caches so consecutive plans resample fresh rows. */
    internal fun resetBucketCache() {
        sharedBuckets.counts.clear()
        sharedBuckets.batches.clear()
        sharedBuckets.exhausted.clear()
        sharedBuckets.novelty.clear()
    }

    /** Planner-scoped session: main + domain buildQueries calls share bucket rows. */
    internal fun beginSharedCacheSession(reuseWarmBuckets: Boolean = false) {
        val cachedEntityCount = sharedBuckets.batches.values.sumOf { it.size }
        if (!reuseWarmBuckets || cachedEntityCount > 2_048 || cachedEntityCount == 0) {
            resetBucketCache()
        } else {
            // Preserve warm sampled bucket batches across an early-swap planning
            // bump; cooldown history prevents stale/repeated emissions.
            sharedBuckets.exhausted.clear()
        }
        sharedCacheSession = true
    }

    internal fun endSharedCacheSession() {
        sharedCacheSession = false
    }

    private fun prepareCacheForCall() {
        if (!sharedCacheSession) resetBucketCache()
    }

    constructor(core: EntityGraphCore, random: Random) : this(
        core = core,
        builder = EntityGraphQueryBuilder(core, random),
        random = random,
    )

    /** Builds validated candidates for a single menu/topic seed. */
    fun buildQueries(
        topic: String,
        category: String = "",
        profile: GraphSamplingProfile,
        maxQueries: Int = EntityGraphQueryBuilder.DEFAULT_QUERIES_PER_TOPIC,
        preferredKinds: Collection<String> = EntityDomainPolicy.preferredKindsFor(category),
        random: Random = this.random,
        candidateFilter: (GraphQueryCandidate) -> Boolean = { true },
    ): List<GraphQueryCandidate> {
        prepareCacheForCall()
        val cap = maxQueries.coerceIn(1, 200)
        val matchedTopic = EntityTextPolicy.collapseWhitespace(topic).trim()
        if (matchedTopic.isEmpty()) return emptyList()
        val seeds = builder.findSeedEntities(
            query = matchedTopic,
            limit = 5,
            preferredKinds = preferredKinds,
        )
        val seed = selectConnectedSeed(seeds, matchedTopic) ?: return emptyList()
        return Session(
            profile = profile,
            random = random,
            candidateFilter = candidateFilter,
            seed = seed,
            matchedTopic = matchedTopic,
            emptyMenu = false,
        ).generate(cap)
    }

    /**
     * Builds a deterministic mix across menu topics. An empty [topics] list means
     * empty-menu mode: entities are sampled directly from the requested 2D buckets.
     */
    fun buildQueries(
        topics: List<EntityGraphQueryBuilder.QueryTopicSeed>,
        profile: GraphSamplingProfile,
        maxQueries: Int = EntityGraphQueryBuilder.DEFAULT_MIX_QUERIES,
        random: Random = this.random,
        candidateFilter: (GraphQueryCandidate) -> Boolean = { true },
        /** Optional empty-menu kind restriction used by the Phase 3.3 domain-quota planner. */
        emptyMenuKinds: Collection<String> = emptyList(),
    ): List<GraphQueryCandidate> {
        prepareCacheForCall()
        val cap = maxQueries.coerceIn(1, 500)
        if (topics.isEmpty()) {
            return Session(
                profile = profile,
                random = random,
                candidateFilter = candidateFilter,
                seed = null,
                matchedTopic = "",
                emptyMenu = true,
                emptyMenuKinds = emptyMenuKinds.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            ).generate(cap)
        }
        val perTopic = minOf(
            cap,
            maxOf(
                EntityGraphQueryBuilder.DEFAULT_QUERIES_PER_TOPIC,
                (cap + topics.size - 1) / topics.size + 4,
            ),
        )
        val lists = topics.map { spec ->
            buildQueries(
                topic = spec.topic,
                category = spec.category,
                profile = profile,
                maxQueries = perTopic,
                preferredKinds = spec.preferredKinds.ifEmpty {
                    EntityDomainPolicy.preferredKindsFor(spec.category)
                },
                random = random,
                candidateFilter = candidateFilter,
            )
        }
        val out = ArrayList<GraphQueryCandidate>()
        val seen = HashSet<String>()
        val pointers = IntArray(lists.size)
        while (out.size < cap) {
            var progressed = false
            for (index in lists.indices) {
                while (pointers[index] < lists[index].size) {
                    val candidate = lists[index][pointers[index]++]
                    if (seen.add(candidate.query.lowercase())) {
                        out += candidate
                        progressed = true
                        break
                    }
                }
                if (out.size >= cap) break
            }
            if (!progressed) break
        }
        if (out.size < cap) {
            val fill = Session(
                profile = profile,
                random = random,
                candidateFilter = candidateFilter,
                seed = null,
                matchedTopic = "",
                emptyMenu = true,
                initialSeen = seen,
            ).generate(cap - out.size)
            for (candidate in fill) {
                if (seen.add(candidate.query.lowercase())) out += candidate
                if (out.size >= cap) break
            }
        }
        return out.take(cap)
    }

    /**
     * Keeps the top-ranked seed unless it has no high-signal relations and an
     * exact-name alternate entity (e.g. the book/TV entry behind a shared topic
     * title) does. That preserves preferred-kind matching for connected seeds
     * and avoids losing genuine hop1/hop2 siblings to an isolated same-name row.
     */
    private fun selectConnectedSeed(
        seeds: List<EntityRecord>,
        matchedTopic: String,
    ): EntityRecord? {
        val first = seeds.firstOrNull() ?: return null
        if (hasHighSignalNeighbor(first)) return first
        val normalizedTopic = EntityTextPolicy.normalizeName(
            EntityQueryGuards.stripEditionJunk(matchedTopic),
        )
        return seeds.drop(1).firstOrNull { candidate ->
            val exactName = candidate.normalizedName == normalizedTopic ||
                EntityTextPolicy.normalizeName(EntityQueryGuards.stripEditionJunk(candidate.name)) ==
                normalizedTopic
            exactName && hasHighSignalNeighbor(candidate)
        } ?: first
    }

    private fun hasHighSignalNeighbor(entity: EntityRecord): Boolean =
        core.outgoingNeighbors(
            entityId = entity.id,
            limit = 1,
            predicates = EntityQueryGuards.HIGH_SIGNAL_PREDICATES,
        ).isNotEmpty()

    private data class BucketKey(
        val popularityTier: String,
        val noveltyTier: NoveltyTier,
    )

    private data class BucketPoolKey(
        val kinds: List<String>,
        val popularityTier: String,
        val noveltyTier: NoveltyTier,
        val referenceYear: Int = 0,
    )

    private class TargetState(
        val entity: EntityRecord,
        val path: String,
        val hopDepth: Int,
        val viaPredicate: String,
        val popularityTier: String,
        val noveltyTier: NoveltyTier,
        val hubEntityId: Long = 0L,
        val hubName: String = "",
    ) {
        var emitted: Int = 0
        var exhausted: Boolean = false
        var bareTried: Boolean = false
        var pairTried: Boolean = false
        var suffixOrder: List<String>? = null
        var suffixCursor: Int = 0
        var suffixEmitted: Int = 0
    }

    private inner class Session(
        profile: GraphSamplingProfile,
        private val random: Random,
        private val candidateFilter: (GraphQueryCandidate) -> Boolean,
        private val seed: EntityRecord?,
        private val matchedTopic: String,
        private val emptyMenu: Boolean,
        initialSeen: Set<String> = emptySet(),
        private val emptyMenuKinds: List<String> = emptyList(),
    ) {
        private val popMix: Double = profile.safePopularityMix
        private val novMix: Double = profile.safeNoveltyMix
        private val referenceYear: Int = profile.safeReferenceYear
        private val popWeights: List<Pair<String, Double>> =
            PopularityTierPolicy.weights(popMix).map { it.key to it.value }
        private val novWeights: List<Pair<NoveltyTier, Double>> =
            NoveltyTierPolicy.weights(novMix).map { it.key to it.value }
        private val seen = HashSet<String>(initialSeen)
        private val statesById = HashMap<Long, TargetState>()
        private val poolByBucket = HashMap<BucketKey, MutableList<TargetState>>()
        private val sampleTarget = if (emptyMenu) 64 else SAMPLE_TARGETS_PER_CALL
        private val samplePage = if (emptyMenu) 128 else SAMPLE_PAGE_SIZE
        private val bucketCounts = sharedBuckets.counts
        private val bucketBatches = sharedBuckets.batches
        private val exhaustedBuckets = sharedBuckets.exhausted
        private val seedDisallowed: Set<String>
        private val seedPhrase: String

        init {
            if (seed == null) {
                seedPhrase = ""
                seedDisallowed = emptySet()
            } else {
                seedPhrase = EntityQueryGuards.toQueryPhrase(seed.name)
                seedDisallowed = setOf(seedPhrase, seed.normalizedName)
                registerGraphState(seed, EntitySamplingPath.SEED, 0, "")
                if (!emptyMenu) {
                    for (neighbor in builder.expandNeighbors(seed)) {
                        val path = if (neighbor.hopDepth == 1) {
                            EntitySamplingPath.HOP1
                        } else {
                            EntitySamplingPath.HOP2
                        }
                        val depth = if (neighbor.hopDepth == 1) 1 else 2
                        registerGraphState(
                            entity = neighbor.entity,
                            path = path,
                            hopDepth = depth,
                            viaPredicate = neighbor.viaPredicate,
                            hubEntityId = neighbor.hubEntityId,
                            hubName = neighbor.hubName,
                        )
                    }
                }
            }
        }

        private fun classifyNovelty(entity: EntityRecord): NoveltyTier =
            sharedBuckets.novelty.getOrPut(entity.id) {
                NoveltyTierPolicy.classify(entity, referenceYear)
            }

        private var activeCap: Int = 0
        private var producedCount: Int = 0

        fun generate(cap: Int): List<GraphQueryCandidate> {
            activeCap = cap
            producedCount = 0
            val out = ArrayList<GraphQueryCandidate>(cap)
            var attempts = 0
            var consecutiveMisses = 0
            val maxAttempts = cap * 16 + 32
            while (out.size < cap && attempts < maxAttempts) {
                attempts++
                val requested = BucketKey(
                    popularityTier = weightedChoice(popWeights, random),
                    noveltyTier = weightedChoice(novWeights, random),
                )
                val candidate = graphCandidateFor(requested) ?: fallbackCandidateFor(requested)
                if (candidate != null) {
                    out += candidate
                    producedCount++
                    consecutiveMisses = 0
                } else {
                    consecutiveMisses++
                    // Exhausted buckets no longer yield; stop instead of
                    // burning thousands of redundant miss loops.
                    if (consecutiveMisses >= 96) break
                }
            }
            return out
        }

        private fun registerGraphState(
            entity: EntityRecord,
            path: String,
            hopDepth: Int,
            viaPredicate: String,
            hubEntityId: Long = 0L,
            hubName: String = "",
        ): TargetState {
            statesById[entity.id]?.let { return it }
            val popularityTier = PopularityTierPolicy.classify(entity.popularity)
            val noveltyTier = classifyNovelty(entity)
            val state = TargetState(
                entity = entity,
                path = path,
                hopDepth = hopDepth,
                viaPredicate = viaPredicate,
                popularityTier = popularityTier,
                noveltyTier = noveltyTier,
                hubEntityId = hubEntityId,
                hubName = hubName,
            )
            statesById[entity.id] = state
            if (noveltyTier != NoveltyTier.FAR_FUTURE) {
                poolByBucket.getOrPut(BucketKey(popularityTier, noveltyTier)) { ArrayList() } += state
            }
            return state
        }

        private fun fallbackStateFor(entity: EntityRecord): TargetState {
            statesById[entity.id]?.let { return it }
            val popularityTier = PopularityTierPolicy.classify(entity.popularity)
            val noveltyTier = classifyNovelty(entity)
            return TargetState(
                entity = entity,
                path = EntitySamplingPath.BUCKET_FALLBACK,
                hopDepth = 0,
                viaPredicate = "",
                popularityTier = popularityTier,
                noveltyTier = noveltyTier,
            ).also { statesById[entity.id] = it }
        }

        private fun graphCandidateFor(requested: BucketKey): GraphQueryCandidate? {
            nextGraphCandidate(requested, siblingsOnly = false)?.let { return it }
            val novOrder = NoveltyTierPolicy.widenOrder(requested.noveltyTier, novMix)
            val novNext = novOrder.getOrNull(1)
            if (novNext != null && novNext != requested.noveltyTier) {
                nextGraphCandidate(
                    BucketKey(requested.popularityTier, novNext),
                    siblingsOnly = false,
                )?.let { return it }
            }
            val popOrder = PopularityTierPolicy.widenOrder(requested.popularityTier, popMix)
            val popNext = popOrder.getOrNull(1)
            if (popNext != null && popNext != requested.popularityTier) {
                nextGraphCandidate(
                    BucketKey(popNext, requested.noveltyTier),
                    siblingsOnly = false,
                )?.let { return it }
            }
            return null
        }

        private fun nextGraphCandidate(
            bucket: BucketKey,
            siblingsOnly: Boolean,
        ): GraphQueryCandidate? {
            val list = poolByBucket[bucket] ?: return null
            val eligible = list
                .filter { state ->
                    !state.exhausted &&
                        state.emitted < MAX_VARIANTS_PER_TARGET &&
                        (!siblingsOnly || state.path == EntitySamplingPath.HOP2)
                }
                .sortedBy { it.emitted }
            for (state in eligible) {
                nextCandidateFor(state)?.let { return it }
            }
            return null
        }

        private fun fallbackCandidateFor(requested: BucketKey): GraphQueryCandidate? {
            val cascade = fallbackCascade(requested)
            for (kinds in fallbackKindSets()) {
                for (bucket in cascade) {
                    val cacheKey = BucketPoolKey(kinds, bucket.popularityTier, bucket.noveltyTier, referenceYear)
                    if (cacheKey in exhaustedBuckets) continue
                    val batch = bucketBatches.getOrPut(cacheKey) { ArrayList() }
                    findCandidateInBatch(batch)?.let { return it }
                    val existingIds = HashSet<Long>(batch.size)
                    for (entity in batch) existingIds += entity.id
                    val stillNeeded = (activeCap - producedCount).coerceAtLeast(1)
                    val more = sampleBucketEntities(kinds, bucket, existingIds, stillNeeded)
                    if (more.isEmpty()) {
                        exhaustedBuckets += cacheKey
                        continue
                    }
                    batch += more
                    findCandidateInBatch(more)?.let { return it }
                }
            }
            return null
        }

        private fun findCandidateInBatch(batch: List<EntityRecord>): GraphQueryCandidate? {
            for (entity in batch) {
                if (seed != null && entity.id == seed.id) continue
                val state = fallbackStateFor(entity)
                if (state.exhausted || state.emitted >= MAX_VARIANTS_PER_TARGET) continue
                nextCandidateFor(state)?.let { return it }
            }
            return null
        }

        private fun fallbackKindSets(): List<List<String>> {
            if (emptyMenu || seed == null) {
                return listOf(if (emptyMenuKinds.isEmpty()) emptyList() else emptyMenuKinds)
            }
            val seedKind = seed.kind
            val domain = EntityDomainPolicy.domainFor(seed)
            val domainKinds = kindsForDomain(domain)
            val out = ArrayList<List<String>>()
            out += listOf(seedKind)
            if (domainKinds.isNotEmpty() && domainKinds != listOf(seedKind)) out += domainKinds
            return out
        }

        private fun kindsForDomain(domain: String): List<String> = when (domain) {
            "Gaming" -> listOf(EntityKinds.GAME)
            "Music" -> listOf(EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM)
            "Film & TV" -> listOf(EntityKinds.TV_SHOW, EntityKinds.FILM, EntityKinds.ANIME)
            "Books & Words" -> listOf(EntityKinds.BOOK)
            "Sports & Movement" -> listOf(EntityKinds.TEAM, EntityKinds.ATHLETE)
            "Science" -> listOf(EntityKinds.SCIENCE)
            "Tech" -> listOf(EntityKinds.TECH)
            "History" -> listOf(EntityKinds.HISTORY)
            "Travel & Places" -> listOf(EntityKinds.PLACE)
            else -> emptyList()
        }

        /**
         * Deterministic 2D widening cascade: exact -> novelty one step -> popularity one
         * step -> remaining novelty/popularity combinations.
         */
        private fun fallbackCascade(requested: BucketKey): List<BucketKey> {
            val out = LinkedHashSet<BucketKey>()
            out += requested
            val novOrder = NoveltyTierPolicy.widenOrder(requested.noveltyTier, novMix)
            val popOrder = PopularityTierPolicy.widenOrder(requested.popularityTier, popMix)
            val novNext = novOrder.getOrNull(1)
            if (novNext != null) out += BucketKey(requested.popularityTier, novNext)
            val popNext = popOrder.getOrNull(1)
            if (popNext != null) out += BucketKey(popNext, requested.noveltyTier)
            for (tier in novOrder.drop(2)) out += BucketKey(requested.popularityTier, tier)
            for (tier in popOrder.drop(2)) out += BucketKey(tier, requested.noveltyTier)
            for (pop in popOrder.drop(1)) {
                for (nov in novOrder.drop(1)) out += BucketKey(pop, nov)
            }
            for (pop in PopularityTierPolicy.ALL_TIERS) {
                for (nov in NoveltyTierPolicy.SAMPLABLE_TIERS) out += BucketKey(pop, nov)
            }
            return out.toList()
        }

        private fun sampleBucketEntities(
            kinds: List<String>,
            bucket: BucketKey,
            excludeIds: Set<Long> = emptySet(),
            needed: Int = SAMPLE_TARGETS_PER_CALL,
        ): List<EntityRecord> {
            val yearRange = NoveltyTierPolicy.yearRange(bucket.noveltyTier, referenceYear) ?: return emptyList()
            val popBounds = PopularityTierPolicy.bounds(bucket.popularityTier)
            val query = EntityBucketQuery(
                kinds = kinds,
                minPopularity = popBounds.min,
                maxPopularity = popBounds.max,
                maxPopularityInclusive = popBounds.maxInclusive,
                minReleaseYear = yearRange.minYear,
                maxReleaseYear = yearRange.maxYear,
                requireNullReleaseYear = yearRange.requireNull,
            )
            val countKey = BucketPoolKey(kinds, bucket.popularityTier, bucket.noveltyTier, referenceYear)
            val count = bucketCounts.getOrPut(countKey) { core.countEntitiesInBucket(query) }
            if (count <= 0L) return emptyList()
            val domainFilter = if (seed != null) EntityDomainPolicy.domainFor(seed) else null
            val targetCount = (needed * 2).coerceIn(8, sampleTarget)
            val out = ArrayList<EntityRecord>(targetCount)
            val seenIds = HashSet<Long>()
            var tries = 0
            while (out.size < targetCount && tries < SAMPLE_OFFSET_TRIES) {
                tries++
                val offset = if (count <= SAMPLE_PAGE_SIZE) {
                    0L
                } else {
                    random.nextLong(0L, count.coerceAtLeast(1L))
                }
                val rows = core.sampleEntitiesInBucket(
                    query = query,
                    limit = samplePage,
                    offset = offset,
                )
                if (rows.isEmpty()) {
                    if (offset > 0L) continue
                    break
                }
                for (entity in rows) {
                    if (entity.id in excludeIds) continue
                    if (!seenIds.add(entity.id)) continue
                    if (!matchesExactBucket(entity, bucket)) continue
                    if (domainFilter != null && EntityDomainPolicy.domainFor(entity) != domainFilter) continue
                    if (!EntityQueryGuards.isQueryableEntity(entity)) continue
                    val phrase = EntityQueryGuards.toQueryPhrase(entity.name)
                    val words = EntityQueryGuards.wordCount(phrase)
                    if (words !in 1..4) continue
                    out += entity
                    if (out.size >= targetCount) break
                }
                if (rows.size < samplePage && offset == 0L) break
            }
            return out
        }

        private fun matchesExactBucket(entity: EntityRecord, bucket: BucketKey): Boolean {
            if (PopularityTierPolicy.classify(entity.popularity) != bucket.popularityTier) return false
            return classifyNovelty(entity) == bucket.noveltyTier
        }

        private fun nextCandidateFor(state: TargetState): GraphQueryCandidate? {
            if (state.exhausted) return null
            val entity = state.entity
            val targetPhrase = EntityQueryGuards.toQueryPhrase(entity.name)
            val targetWords = EntityQueryGuards.wordCount(targetPhrase)
            val disallowed = when (state.path) {
                EntitySamplingPath.HOP1,
                EntitySamplingPath.HOP2,
                -> seedDisallowed
                EntitySamplingPath.SEED -> emptySet()
                else -> seedDisallowed
            }
            while (state.emitted < MAX_VARIANTS_PER_TARGET) {
                if (!state.bareTried) {
                    state.bareTried = true
                    if (targetWords in 2..4) {
                        val template = when (state.path) {
                            EntitySamplingPath.SEED -> GraphQueryTemplates.SEED_BARE
                            EntitySamplingPath.HOP1 -> GraphQueryTemplates.NEIGHBOR_BARE
                            EntitySamplingPath.HOP2 -> GraphQueryTemplates.SIBLING_BARE
                            else -> GraphQueryTemplates.BUCKET_BARE
                        }
                        buildCandidate(state, targetPhrase, template, disallowed)?.let {
                            state.emitted++
                            return it
                        }
                    }
                    continue
                }
                if (state.path == EntitySamplingPath.HOP1 && !state.pairTried) {
                    state.pairTried = true
                    if (seedPhrase.isNotBlank() && targetPhrase.isNotBlank()) {
                        val pair = "$seedPhrase $targetPhrase"
                        if (EntityQueryGuards.wordCount(pair) in 2..4 &&
                            targetPhrase != seedPhrase &&
                            !targetPhrase.split(' ').all { it in seedPhrase.split(' ') }
                        ) {
                            buildCandidate(
                                state,
                                pair,
                                GraphQueryTemplates.SEED_NEIGHBOR_PAIR,
                                disallowed,
                            )?.let {
                                state.emitted++
                                return it
                            }
                        }
                    }
                    continue
                }
                if (state.suffixEmitted < MAX_SUFFIX_VARIANTS_PER_TARGET && targetWords in 1..3) {
                    val order = state.suffixOrder ?: NoveltySuffixPolicy.orderedSuffixes(
                        domain = EntityDomainPolicy.domainFor(entity),
                        topic = targetPhrase,
                        tier = state.noveltyTier,
                        random = random,
                    ).also { state.suffixOrder = it }
                    var built: GraphQueryCandidate? = null
                    while (state.suffixCursor < order.size) {
                        val suffix = order[state.suffixCursor++]
                        val query = suffixQuery(targetPhrase, suffix) ?: continue
                        val candidate = buildCandidate(
                            state = state,
                            rawQuery = query,
                            templateId = when (state.path) {
                                EntitySamplingPath.SEED -> GraphQueryTemplates.SEED_SUFFIX
                                EntitySamplingPath.HOP1 -> GraphQueryTemplates.NEIGHBOR_SUFFIX
                                EntitySamplingPath.HOP2 -> GraphQueryTemplates.SIBLING_SUFFIX
                                else -> GraphQueryTemplates.BUCKET_SUFFIX
                            },
                            disallowedNames = disallowed,
                            suffix = suffix,
                        )
                        if (candidate != null) {
                            state.suffixEmitted++
                            built = candidate
                            break
                        }
                    }
                    if (built != null) {
                        state.emitted++
                        return built
                    }
                }
                break
            }
            state.exhausted = true
            return null
        }

        private fun suffixQuery(targetPhrase: String, suffix: String): String? {
            val cleanSuffix = suffix.trim().lowercase()
            if (cleanSuffix.isEmpty()) return null
            val entityWords = EntityQueryGuards.wordCount(targetPhrase)
            if (entityWords <= 0 || entityWords >= 4) return null
            val suffixWords = EntityQueryGuards.wordCount(cleanSuffix)
            if (entityWords + suffixWords !in 2..4) return null
            val entityTokens = targetPhrase.split(' ').filter { it.isNotBlank() }.toSet()
            val suffixTokens = cleanSuffix.split(' ').filter { it.isNotBlank() }
            if (suffixTokens.all { it in entityTokens }) return null
            return "$targetPhrase $cleanSuffix"
        }

        private fun buildCandidate(
            state: TargetState,
            rawQuery: String,
            templateId: String,
            disallowedNames: Set<String>,
            suffix: String? = null,
        ): GraphQueryCandidate? {
            val target = state.entity
            if (!EntityQueryGuards.isQueryableEntity(target, disallowedNormalizedNames = disallowedNames)) {
                return null
            }
            if (state.path != EntitySamplingPath.SEED && seed != null && target.id == seed.id) return null
            val query = EntityTextPolicy.collapseWhitespace(rawQuery).trim().lowercase()
            if (query.isEmpty()) return null
            val words = EntityQueryGuards.wordCount(query)
            if (words !in 2..4) return null
            val tokens = query.split(' ').filter { it.isNotBlank() }
            if (tokens.size !in 2..4) return null
            if (tokens.size != tokens.toSet().size) return null
            if (EntityQueryGuards.isUrlOrDomain(query)) return null
            if (EntityQueryGuards.looksLikeBareYearOrCode(query)) return null
            if (!QueryMixPolicy.isPlausibleQuery(query)) return null
            if (!QueryMixPolicy.isKeywordQuery(query)) return null
            if (!EntityQueryGuards.screenGeneratedQuery(query)) return null
            if (query in seen) return null
            if (suffix != null) {
                val domain = EntityDomainPolicy.domainFor(target)
                val targetPhrase = EntityQueryGuards.toQueryPhrase(target.name)
                if (!TopicSuffixPolicy.isSuffixAllowed(domain, targetPhrase, suffix)) return null
            }
            val candidate = GraphQueryCandidate(
                query = query,
                seedEntityId = seed?.id ?: target.id,
                targetEntityId = target.id,
                matchedTopic = if (emptyMenu) target.name else matchedTopic,
                hopDepth = state.hopDepth,
                viaPredicate = state.viaPredicate,
                kind = target.kind,
                domain = EntityDomainPolicy.domainFor(target),
                popularityScore = target.popularity.coerceIn(0.0, 1.0),
                releaseYear = target.releaseYear,
                source = target.source,
                templateId = templateId,
                popularityTier = state.popularityTier,
                noveltyTier = state.noveltyTier.id,
                samplingPath = state.path,
                hubEntityId = state.hubEntityId,
                hubName = state.hubName,
                targetEntityName = target.name,
            )
            if (!candidateFilter(candidate)) return null
            seen += query
            return candidate
        }
    }

    companion object {
        const val MAX_VARIANTS_PER_TARGET: Int = 3
        const val MAX_SUFFIX_VARIANTS_PER_TARGET: Int = 2
        private const val SAMPLE_TARGETS_PER_CALL: Int = 48
        private const val SAMPLE_PAGE_SIZE: Int = 96
        private const val SAMPLE_OFFSET_TRIES: Int = 4

        private fun <T> weightedChoice(weights: List<Pair<T, Double>>, random: Random): T {
            val total = weights.sumOf { it.second.coerceAtLeast(0.0) }
            if (total <= 0.0) return weights[random.nextInt(weights.size)].first
            var target = random.nextDouble() * total
            for ((value, weight) in weights) {
                target -= weight.coerceAtLeast(0.0)
                if (target <= 0.0) return value
            }
            return weights.last().first
        }
    }
}

private fun smoothStep(t: Double): Double {
    val clamped = t.coerceIn(0.0, 1.0)
    return clamped * clamped * (3.0 - 2.0 * clamped)
}

private fun blend(start: Double, end: Double, transition: Double): Double =
    start + (end - start) * transition
