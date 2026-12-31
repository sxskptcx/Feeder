package com.example.feeder.benchmark

import com.example.feeder.discovery.FallbackQueryPolicy
import com.example.feeder.discovery.GraphQueryProvider
import com.example.feeder.discovery.GraphQueryPool
import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.mix
import com.example.feeder.discovery.route
import com.example.feeder.discovery.SourceQueryRouter
import com.example.feeder.discovery.SourceWeightPolicy
import com.example.feeder.discovery.TopicSuffixPolicy
import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityQueryGuards
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.EntitySamplingPath
import com.example.feeder.graph.EntityTextPolicy
import com.example.feeder.graph.GraphDiversityDomains
import com.example.feeder.graph.GraphQueryCandidate
import com.example.feeder.graph.GraphSqlDriver
import com.example.feeder.graph.NoveltyTierPolicy
import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import kotlin.math.round
import kotlin.random.Random

/**
 * Phase 3.5 offline before/after comparison harness.
 *
 * Reuses the exact Phase 0 [QueryBenchmarkHarness] five-profile definitions and pure
 * `graphPool = null` path, then runs the same profiles against the real 402,792-entity
 * graph through [GraphQueryProvider] (planner + sampler), [QueryMixPolicy] and
 * [SourceQueryRouter]. Every run is deterministic for the recorded seeds/nowMs.
 *
 * Entity specificity is measured with ONE shared text-matching rule over the full
 * entity table for Before, Phase 1 and After (never a provenance shortcut for After).
 */
object QueryComparisonHarness {

    const val SCHEMA: String = "feeder-query-comparison-v1"
    const val REFERENCE_YEAR: Int = 2026
    const val FIXED_NOW_MS: Long = 1_800_000_000_000L
    const val GRAPH_NOVELTY_MIX: Double = 0.5
    const val QUERIES_PER_PROFILE: Int = QueryBenchmarkHarness.QUERIES_PER_PROFILE

    private val WORD_REGEX = Regex("[\\p{L}\\p{N}']+")

    private val KNOWN_SUFFIXES: List<String> = (
        TopicSuffixPolicy.UNIVERSAL_SUFFIXES +
            TopicSuffixPolicy.CATEGORY_SUFFIXES.values.flatten()
        )
        .map { EntityTextPolicy.normalizeName(it) }
        .filter { it.isNotBlank() }
        .distinct()
        .sortedByDescending { it.length }

    private val KIND_ORDER: List<String> = listOf(
        "game", "music_artist", "tv_show", "film", "anime", "book", "album",
        "team", "athlete", "science", "tech", "history", "place", "creator",
        "topic", "other",
    )

    data class GraphEntity(
        val id: Long,
        val source: String,
        val name: String,
        val normalizedName: String,
        val kind: String,
        val popularity: Double,
        val releaseYear: Int?,
        val noveltyTier: String,
    )

    data class EntityHit(
        val entity: GraphEntity,
        val matchType: String,
        val matchedPhrase: String,
        val rank: Int,
    ) {
        val matchTypeRank: Int get() = rank
    }

    data class BenchQuery(
        val text: String,
        val reason: String,
        val weight: Double,
        val menuItem: String,
        val routedSources: List<String>,
        val candidate: GraphQueryCandidate? = null,
        val provenance: QueryMixPolicy.QueryProvenance = QueryMixPolicy.QueryProvenance(),
    )

    data class ProfileRun(
        val profile: QueryBenchmarkHarness.Profile,
        val noveltyMix: Double,
        val referenceYear: Int,
        val planRandomSeed: Int,
        val mixRandomSeed: Int,
        val routingRandomSeed: Int,
        val mix: QueryMixPolicy.Mix,
        val routing: SourceQueryRouter.Plan,
        val pool: GraphQueryPool,
        val queries: List<BenchQuery>,
        val metrics: Map<String, Any?>,
        val planningWallMs: Long,
        val mixMs: Long,
        val routingMs: Long,
        val totalGenerationMs: Long,
        val samplingPathCounts: Map<String, Int>,
        val hopDepthCounts: Map<Int, Int>,
        val domainCounts: Map<String, Int>,
        val routedDomainDistribution: Map<String, Int>,
        val perSourceDomains: Map<String, Map<String, Int>>,
    )

    /** Entity matcher backed by indexed SQL lookups; the same rule is applied to every phase. */
    class EntityMatcher private constructor(
        private val hitsByQuery: Map<String, List<EntityHit>>,
    ) {
        fun hitsFor(text: String): List<EntityHit> =
            hitsByQuery[EntityTextPolicy.normalizeName(text)].orEmpty()

        fun primaryFor(text: String): EntityHit? = selectPrimary(hitsFor(text))

        companion object {
            fun load(
                driver: GraphSqlDriver,
                queries: Collection<String>,
                referenceYear: Int,
            ): EntityMatcher {
                val normalizedQueries = queries
                    .map { EntityTextPolicy.normalizeName(it) }
                    .filter { it.isNotEmpty() }
                    .distinct()
                val candidateNames = LinkedHashSet<String>()
                for (norm in normalizedQueries) candidateNames += candidatePhrases(norm)
                val entitiesByName = HashMap<String, MutableList<GraphEntity>>()
                val names = candidateNames.toList()
                var offset = 0
                while (offset < names.size) {
                    val end = minOf(offset + 300, names.size)
                    val chunk = names.subList(offset, end)
                    val placeholders = chunk.joinToString(",") { "?" }
                    driver.query(
                        "SELECT id, source, name, normalized_name, kind, popularity, release_year, " +
                            "tags, extra FROM entities WHERE normalized_name IN ($placeholders)",
                        { bind ->
                            for ((index, name) in chunk.withIndex()) bind.text(index + 1, name)
                        },
                    ) { row ->
                        val releaseYear = if (row.isNull(6)) null else row.long(6).toInt()
                        val name = row.text(2)
                        val normalized = row.text(3)
                        val kind = row.text(4)
                        val source = row.text(1)
                        val tags = EntityTextPolicy.decodeList(row.text(7))
                        val extra = row.text(8)
                        val record = EntityRecord(
                            id = row.long(0),
                            source = source,
                            sourceId = "",
                            name = name,
                            normalizedName = normalized,
                            kind = kind,
                            tags = tags,
                            popularity = row.double(5),
                            releaseYear = releaseYear,
                            extra = extra,
                        )
                        val tier = NoveltyTierPolicy.classify(record, referenceYear).id
                        entitiesByName.getOrPut(normalized) { ArrayList() } += GraphEntity(
                            id = record.id,
                            source = source,
                            name = name,
                            normalizedName = normalized,
                            kind = kind,
                            popularity = record.popularity.coerceIn(0.0, 1.0),
                            releaseYear = releaseYear,
                            noveltyTier = tier,
                        )
                    }
                    offset = end
                }

                val hits = HashMap<String, List<EntityHit>>()
                for (norm in normalizedQueries) {
                    val best = LinkedHashMap<Long, EntityHit>()
                    fun consider(phrase: String, type: String, rank: Int) {
                        val matches = entitiesByName[phrase] ?: return
                        for (entity in matches) {
                            val existing = best[entity.id]
                            if (existing == null || rank < existing.rank) {
                                best[entity.id] = EntityHit(entity, type, phrase, rank)
                            }
                        }
                    }
                    val tokens = norm.split(' ').filter { it.isNotEmpty() }
                    consider(norm, "exact", 0)
                    for (suffix in KNOWN_SUFFIXES) {
                        if (norm.length <= suffix.length + 1) continue
                        if (!norm.endsWith(" $suffix")) continue
                        val prefix = norm.substring(0, norm.length - suffix.length - 1).trim()
                        if (prefix.isNotEmpty()) consider(prefix, "entity_suffix", 1)
                    }
                    if (tokens.size >= 2) {
                        val maxN = minOf(5, tokens.size)
                        for (n in 2..maxN) {
                            for (start in 0..tokens.size - n) {
                                val phrase = tokens.subList(start, start + n).joinToString(" ")
                                if (phrase != norm) consider(phrase, "multiword_phrase", 2)
                            }
                        }
                        for (cut in 1 until tokens.size) {
                            val left = tokens.subList(0, cut).joinToString(" ")
                            val right = tokens.subList(cut, tokens.size).joinToString(" ")
                            consider(left, "two_entity_pair", 3)
                            consider(right, "two_entity_pair", 3)
                        }
                    }
                    hits[norm] = best.values.toList()
                }
                return EntityMatcher(hits)
            }

            private fun candidatePhrases(norm: String): List<String> {
                val out = LinkedHashSet<String>()
                out += norm
                val tokens = norm.split(' ').filter { it.isNotEmpty() }
                for (suffix in KNOWN_SUFFIXES) {
                    if (norm.length <= suffix.length + 1) continue
                    if (!norm.endsWith(" $suffix")) continue
                    val prefix = norm.substring(0, norm.length - suffix.length - 1).trim()
                    if (prefix.isNotEmpty()) out += prefix
                }
                if (tokens.size >= 2) {
                    val maxN = minOf(5, tokens.size)
                    for (n in 2..maxN) {
                        for (start in 0..tokens.size - n) {
                            out += tokens.subList(start, start + n).joinToString(" ")
                        }
                    }
                    for (cut in 1 until tokens.size) {
                        out += tokens.subList(0, cut).joinToString(" ")
                        out += tokens.subList(cut, tokens.size).joinToString(" ")
                    }
                }
                return out.toList()
            }

            private fun selectPrimary(hits: List<EntityHit>): EntityHit? = hits.sortedWith(
                compareBy<EntityHit> { it.rank }
                    .thenByDescending { EntityQueryGuards.wordCount(it.matchedPhrase) }
                    .thenBy { KIND_ORDER.indexOf(it.entity.kind).let { i -> if (i < 0) 99 else i } }
                    .thenByDescending { it.entity.popularity }
                    .thenBy { it.entity.id },
            ).firstOrNull()
        }
    }

    fun runAfterProfiles(core: EntityGraphCore): List<ProfileRun> =
        QueryBenchmarkHarness.profiles().map { profile ->
            runAfter(
                profile = profile,
                core = core,
                noveltyMix = GRAPH_NOVELTY_MIX,
                referenceYear = REFERENCE_YEAR,
                nowMs = FIXED_NOW_MS,
                planRandomSeed = profile.seed + 3_500,
                mixRandomSeed = profile.seed,
                routingRandomSeed = profile.seed + 17,
            )
        }

    fun runNoveltySweep(core: EntityGraphCore): List<ProfileRun> {
        val profiles = QueryBenchmarkHarness.profiles()
        val empty = profiles.first { it.name == "empty_menu" }
        val seeded = profiles.first { it.name == "gaming_music_menu" }
        val mixes = listOf(0.0, 0.5, 1.0)
        val out = ArrayList<ProfileRun>()
        for (profile in listOf(empty, seeded)) {
            for (noveltyMix in mixes) {
                val tag = (noveltyMix * 10).toInt()
                out += runAfter(
                    profile = profile,
                    core = core,
                    noveltyMix = noveltyMix,
                    referenceYear = REFERENCE_YEAR,
                    nowMs = FIXED_NOW_MS,
                    planRandomSeed = profile.seed + 7_000 + tag * 13,
                    mixRandomSeed = profile.seed + tag * 101,
                    routingRandomSeed = profile.seed + 17 + tag * 31,
                )
            }
        }
        return out
    }

    fun runPureProfiles(): Pair<List<BenchQuery>, Map<String, List<BenchQuery>>> {
        val results = QueryBenchmarkHarness.runAll()
        val all = ArrayList<BenchQuery>()
        val byName = LinkedHashMap<String, List<BenchQuery>>()
        for (result in results) {
            val queries = result.queries.map { q ->
                BenchQuery(
                    text = q.text,
                    reason = q.reason,
                    weight = q.weight,
                    menuItem = q.menuItem,
                    routedSources = q.routedSources,
                )
            }
            byName[result.profile.name] = queries
            all += queries
        }
        return all to byName
    }

    fun loadPhase1Queries(root: File): Map<String, List<BenchQuery>> {
        val file = File(root, "app/src/test/resources/benchmarks/queries_phase1.json")
        val parsed = Json.parseToJsonElement(file.readText()).jsonObject
        val out = LinkedHashMap<String, List<BenchQuery>>()
        for (profileElement in parsed.getValue("profiles").jsonArray) {
            val profile = profileElement.jsonObject
            val name = profile.getValue("name").jsonPrimitive.content
            val queries = profile.getValue("queries").jsonArray.map { element ->
                val q = element.jsonObject
                BenchQuery(
                    text = q.getValue("text").jsonPrimitive.content,
                    reason = q.getValue("reason").jsonPrimitive.content,
                    weight = q.getValue("weight").jsonPrimitive.content.toDouble(),
                    menuItem = q.getValue("menuItem").jsonPrimitive.content,
                    routedSources = q.getValue("routedSources").jsonArray
                        .map { it.jsonPrimitive.content },
                )
            }
            out[name] = queries
        }
        return out
    }

    fun runAfter(
        profile: QueryBenchmarkHarness.Profile,
        core: EntityGraphCore,
        noveltyMix: Double,
        referenceYear: Int,
        nowMs: Long,
        planRandomSeed: Int,
        mixRandomSeed: Int,
        routingRandomSeed: Int,
    ): ProfileRun {
        val provider = GraphQueryProvider(
            openCore = { core },
            historyReader = { emptyList() },
            clock = { nowMs },
            referenceYear = referenceYear,
        )
        val userProfile = StoredUserProfile(
            menuItems = profile.menu.mapIndexed { index, seed ->
                StoredMenuItem(
                    id = "bench-${profile.name}-$index",
                    topic = seed.topic,
                    weight = seed.weight,
                    category = seed.category,
                    subcategory = seed.subcategory,
                    kind = MenuItemKind.TOPIC,
                )
            },
            comfortMix = profile.comfort,
            formatMix = profile.formatMix,
            popularityMix = profile.popularityMix,
        )
        val totalStart = System.nanoTime()
        val planStart = System.nanoTime()
        val pool = runBlocking {
            provider.planForProfile(
                profile = userProfile,
                blacklist = profile.blacklist,
                targetCount = QUERIES_PER_PROFILE,
                noveltyMix = noveltyMix,
                referenceYear = referenceYear,
                nowMs = nowMs,
                random = Random(planRandomSeed),
            )
        }
        val planningWallMs = elapsedMs(planStart)
        val mixStart = System.nanoTime()
        val mix = QueryMixPolicy.mix(
            menu = profile.menu,
            comfort = profile.comfort,
            formatMix = profile.formatMix,
            blacklist = profile.blacklist,
            count = QUERIES_PER_PROFILE,
            random = Random(mixRandomSeed),
            allowedLanguages = emptyList(),
            popularityMix = profile.popularityMix,
            recentQueries = emptyList(),
            graphPool = pool,
        )
        val mixMs = elapsedMs(mixStart)
        val routeStart = System.nanoTime()
        val routing = SourceQueryRouter.route(
            queries = mix.queries,
            weights = profile.sourceWeights,
            available = SourceWeightPolicy.SOURCES.toSet(),
            maxPerSource = SourceQueryRouter.MAX_PER_SOURCE,
            allowedLanguages = emptyList(),
            random = Random(routingRandomSeed),
        )
        val routingMs = elapsedMs(routeStart)
        val totalGenerationMs = elapsedMs(totalStart)

        val sourceByText = HashMap<String, MutableList<String>>()
        for (source in SourceWeightPolicy.SOURCES) {
            for (query in routing.routes[source].orEmpty()) {
                sourceByText.getOrPut(query.text.lowercase()) { ArrayList() } += source
            }
        }
        val candidateByText = pool.candidates.associateBy { it.query.lowercase() }
        val queries = mix.queries.map { q ->
            val candidate = if (q.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH) {
                candidateByText[q.text.lowercase()]
            } else {
                null
            }
            BenchQuery(
                text = q.text,
                reason = q.reason,
                weight = q.weight,
                menuItem = q.menuItem,
                routedSources = sourceByText[q.text.lowercase()].orEmpty().distinct(),
                candidate = candidate,
                provenance = q.provenance,
            )
        }
        val menuCategories = profile.menu.associate { it.topic.lowercase() to it.category }
        fun domainOfText(q: BenchQuery): String = domainOf(q, menuCategories)
        val samplingPathCounts = linkedMapOf(
            EntitySamplingPath.SEED to 0,
            EntitySamplingPath.HOP1 to 0,
            EntitySamplingPath.HOP2 to 0,
            EntitySamplingPath.BUCKET_FALLBACK to 0,
        ).mapValues { (path, _) ->
            queries.count {
                it.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH &&
                    it.provenance.samplingPath == path
            }
        }
        val hopDepthCounts = (0..2).associateWith { depth ->
            queries.count {
                it.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH &&
                    it.provenance.hopDepth == depth
            }
        }
        val domainCounts = queries.groupingBy(::domainOfText).eachCount()
            .toSortedMap()
        val routedDomainDistribution = LinkedHashMap<String, Int>()
        for ((_, routed) in routing.routes) {
            for (q in routed) {
                val domain = when {
                    q.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH -> {
                        val bench = queries.firstOrNull { it.text.equals(q.text, ignoreCase = true) }
                        if (bench != null) domainOfText(bench) else {
                            val candidate = candidateByText[q.text.lowercase()]
                            if (candidate != null) {
                                GraphDiversityDomains.normalizeDomain(candidate.domain)
                            } else {
                                "Other"
                            }
                        }
                    }
                    q.menuItem.isNotBlank() && menuCategories[q.menuItem.lowercase()] != null ->
                        GraphDiversityDomains.normalizeDomain(
                            menuCategories.getValue(q.menuItem.lowercase()),
                        )
                    else -> FallbackQueryPolicy.longestTopicPrefix(q.text.lowercase())
                        ?.let { (_, category) -> GraphDiversityDomains.normalizeDomain(category) }
                        ?: "Other"
                }
                routedDomainDistribution[domain] = (routedDomainDistribution[domain] ?: 0) + 1
            }
        }
        val routedDomainSorted = routedDomainDistribution.toSortedMap()
        val perSourceDomains = LinkedHashMap<String, Map<String, Int>>()
        for (source in SourceWeightPolicy.SOURCES) {
            val counts = LinkedHashMap<String, Int>()
            for (q in routing.routes[source].orEmpty()) {
                val bench = queries.firstOrNull { it.text.equals(q.text, ignoreCase = true) }
                val domain = if (bench != null) {
                    domainOfText(bench)
                } else {
                    val candidate = candidateByText[q.text.lowercase()]
                    when {
                        candidate != null -> GraphDiversityDomains.normalizeDomain(candidate.domain)
                        q.menuItem.isNotBlank() && menuCategories[q.menuItem.lowercase()] != null ->
                            GraphDiversityDomains.normalizeDomain(
                                menuCategories.getValue(q.menuItem.lowercase()),
                            )
                        else -> FallbackQueryPolicy.longestTopicPrefix(q.text.lowercase())
                            ?.let { (_, category) -> GraphDiversityDomains.normalizeDomain(category) }
                            ?: "Other"
                    }
                }
                counts[domain] = (counts[domain] ?: 0) + 1
            }
            perSourceDomains[source] = counts.toSortedMap()
        }
        // Metrics are filled after the shared entity matcher has loaded all query texts.
        return ProfileRun(
            profile = profile,
            noveltyMix = noveltyMix,
            referenceYear = referenceYear,
            planRandomSeed = planRandomSeed,
            mixRandomSeed = mixRandomSeed,
            routingRandomSeed = routingRandomSeed,
            mix = mix,
            routing = routing,
            pool = pool,
            queries = queries,
            metrics = emptyMap(),
            planningWallMs = planningWallMs,
            mixMs = mixMs,
            routingMs = routingMs,
            totalGenerationMs = totalGenerationMs,
            samplingPathCounts = samplingPathCounts,
            hopDepthCounts = hopDepthCounts,
            domainCounts = domainCounts,
            routedDomainDistribution = routedDomainSorted,
            perSourceDomains = perSourceDomains,
        )
    }

    fun withMetrics(
        run: ProfileRun,
        matcher: EntityMatcher,
    ): ProfileRun = run.copy(metrics = evaluateMetrics(run.profile, run.queries, matcher, run.referenceYear))

    fun evaluateMetrics(
        profile: QueryBenchmarkHarness.Profile,
        queries: List<BenchQuery>,
        matcher: EntityMatcher,
        referenceYear: Int,
    ): Map<String, Any?> {
        val generated = queries.map {
            QueryBenchmarkHarness.GeneratedQuery(
                text = it.text,
                reason = it.reason,
                weight = it.weight,
                menuItem = it.menuItem,
                routedSources = it.routedSources,
            )
        }
        val menuCategories = profile.menu.associate { it.topic.lowercase() to it.category }
        val out = LinkedHashMap<String, Any?>()
        out += QueryBenchmarkHarness.computeMetrics(generated, menuCategories)
        val total = queries.size
        if (total == 0) return out

        val strictValid = queries.count {
            QueryMixPolicy.isPlausibleQuery(it.text) &&
                QueryMixPolicy.isKeywordQuery(it.text) &&
                words(it.text).size in 2..4
        }
        out["strict_2_to_4_valid_pct"] = pct(strictValid, total)

        val primaries = HashMap<String, EntityHit?>()
        for (q in queries) {
            if (q.text !in primaries) primaries[q.text] = matcher.primaryFor(q.text)
        }
        fun isRawHeadline(q: BenchQuery): Boolean {
            val candidateSource = q.candidate?.source?.lowercase()
            if (candidateSource != null) {
                return candidateSource in EntityQueryGuards.RAW_HEADLINE_SOURCES
            }
            return primaries[q.text]?.entity?.source?.lowercase() in
                EntityQueryGuards.RAW_HEADLINE_SOURCES
        }
        val notPlausible = queries.count { !QueryMixPolicy.isPlausibleQuery(it.text) }
        val urlDomain = queries.count { EntityQueryGuards.isUrlOrDomain(it.text) }
        val rawHeadline = queries.count(::isRawHeadline)
        val noisyHub = queries.count { q ->
            q.candidate?.viaPredicate?.lowercase() in EntityQueryGuards.EXCLUDED_HUB_PREDICATES
        }
        val junk = queries.count { q ->
            !QueryMixPolicy.isPlausibleQuery(q.text) ||
                EntityQueryGuards.isUrlOrDomain(q.text) ||
                isRawHeadline(q) ||
                q.candidate?.viaPredicate?.lowercase() in EntityQueryGuards.EXCLUDED_HUB_PREDICATES
        }
        out["gibberish_or_implausible_pct"] = pct(notPlausible, total)
        out["url_domain_pct"] = pct(urlDomain, total)
        out["raw_headline_source_pct"] = pct(rawHeadline, total)
        out["noisy_hub_predicate_pct"] = pct(noisyHub, total)
        out["junk_pct"] = pct(junk, total)

        val domainCounts = queries.groupingBy { domainOf(it, menuCategories) }.eachCount().toSortedMap()
        out["domain_spread_count"] = domainCounts.size
        out["domain_distribution"] = domainCounts
        val maxShare = domainCounts.values.maxOrNull() ?: 0
        out["max_domain_share_pct"] = pct(maxShare, total)
        val specificQueries = queries.count { primaries[it.text] != null }
        val distinctPrimaryIds = queries.mapNotNull { primaries[it.text]?.entity?.id }.distinct()
        out["specific_entity_query_pct"] = pct(specificQueries, total)
        out["specific_entity_distinct_count"] = distinctPrimaryIds.size
        out["specific_entity_unique_ratio_pct"] = pct(distinctPrimaryIds.size, total)

        val graphQueries = queries.filter {
            it.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH
        }
        val targetVerified = graphQueries.count { q ->
            val targetId = q.provenance.targetEntityId
            targetId != 0L && matcher.hitsFor(q.text).any { it.entity.id == targetId }
        }
        out["graph_target_entity_verified_pct"] = pct(targetVerified, graphQueries.size)

        fun effectivePop(q: BenchQuery): Double? {
            val graph = q.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH
            val candidate = q.candidate
            if (graph && candidate != null) return candidate.popularityScore.coerceIn(0.0, 1.0)
            return primaries[q.text]?.entity?.popularity?.coerceIn(0.0, 1.0)
        }
        fun effectiveYear(q: BenchQuery): Int? {
            val graph = q.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH
            val candidate = q.candidate
            if (graph && candidate != null) return candidate.releaseYear
            return primaries[q.text]?.entity?.releaseYear
        }
        fun effectiveTier(q: BenchQuery): String? {
            val graph = q.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH
            val candidate = q.candidate
            if (graph && candidate != null) {
                return candidate.noveltyTier.ifBlank { null }
            }
            return primaries[q.text]?.entity?.noveltyTier
        }
        val allPops = queries.mapNotNull(::effectivePop)
        val graphPops = graphQueries.mapNotNull { it.candidate?.popularityScore?.coerceIn(0.0, 1.0) }
        out["obscure_long_tail_pct"] = pct(allPops.count { it < 0.25 }, total)
        out["graph_obscure_long_tail_pct"] = pct(graphPops.count { it < 0.25 }, graphQueries.size)
        out["popularity_percentiles"] = percentiles(allPops)
        out["graph_popularity_percentiles"] = percentiles(graphPops)

        val allNovelty = noveltyStats(queries.map { effectiveTier(it) to effectiveYear(it) }, referenceYear)
        val graphNovelty = noveltyStats(
            graphQueries.map { q ->
                val tier = effectiveTier(q)
                tier to effectiveYear(q)
            },
            referenceYear,
        )
        out["all_novelty"] = allNovelty
        out["graph_novelty"] = graphNovelty
        out["far_future_count"] = allNovelty["far_future_count"] ?: 0
        out["graph_far_future_count"] = graphNovelty["far_future_count"] ?: 0
        return out
    }

    fun aggregateMetrics(
        profiles: List<QueryBenchmarkHarness.Profile>,
        queries: List<BenchQuery>,
        matcher: EntityMatcher,
        referenceYear: Int,
    ): Map<String, Any?> {
        val merged = QueryBenchmarkHarness.Profile(
            name = "aggregate",
            description = "All five profiles",
            menu = profiles.flatMap { it.menu }.distinctBy { it.topic.lowercase() },
            comfort = 0.5,
            formatMix = 0.5,
            popularityMix = 0.5,
            seed = 0,
        )
        return evaluateMetrics(merged, queries, matcher, referenceYear)
    }

    private fun domainOf(
        q: BenchQuery,
        menuCategories: Map<String, String>,
    ): String {
        if (q.provenance.domain.isNotBlank()) {
            return GraphDiversityDomains.normalizeDomain(q.provenance.domain)
        }
        val item = q.menuItem.lowercase()
        if (item.isNotBlank()) {
            menuCategories[item]?.let { return GraphDiversityDomains.normalizeDomain(it) }
        }
        FallbackQueryPolicy.longestTopicPrefix(q.text.lowercase())?.let { (_, category) ->
            return GraphDiversityDomains.normalizeDomain(category)
        }
        return "Other"
    }

    private fun noveltyStats(items: List<Pair<String?, Int?>>, referenceYear: Int): Map<String, Any?> {
        val total = items.size
        val tiers = items.groupingBy { it.first ?: "UNKNOWN" }.eachCount()
        val years = items.mapNotNull { it.second }.sorted()
        val farFutureCount = items.count { (_, year) ->
            year != null && year > referenceYear + 2
        }
        val farFutureTierCount = tiers["FAR_FUTURE"] ?: 0
        val fresh = tiers["FRESH"] ?: 0
        val upcoming = tiers["UPCOMING"] ?: 0
        return linkedMapOf(
            "total" to total,
            "with_release_year" to years.size,
            "known_year_pct" to pct(years.size, total),
            "median_release_year" to medianNumber(years),
            "archive" to (tiers["ARCHIVE"] ?: 0),
            "archive_pct" to pct(tiers["ARCHIVE"] ?: 0, total),
            "modern" to (tiers["MODERN"] ?: 0),
            "modern_pct" to pct(tiers["MODERN"] ?: 0, total),
            "fresh" to fresh,
            "fresh_pct" to pct(fresh, total),
            "upcoming" to upcoming,
            "upcoming_pct" to pct(upcoming, total),
            "fresh_plus_upcoming" to fresh + upcoming,
            "fresh_plus_upcoming_pct" to pct(fresh + upcoming, total),
            "evergreen" to (tiers["EVERGREEN"] ?: 0),
            "evergreen_pct" to pct(tiers["EVERGREEN"] ?: 0, total),
            "far_future" to farFutureTierCount,
            "far_future_pct" to pct(farFutureTierCount, total),
            "release_year_far_future_count" to farFutureCount,
            "unknown_tier" to (tiers["UNKNOWN"] ?: 0),
        )
    }

    private fun percentiles(values: List<Double>): Map<String, Any?> {
        if (values.isEmpty()) {
            return linkedMapOf(
                "count" to 0,
                "p25" to null,
                "median" to null,
                "p75" to null,
            )
        }
        val sorted = values.sorted()
        return linkedMapOf(
            "count" to sorted.size,
            "p25" to round3(percentile(sorted, 0.25)),
            "median" to round3(percentile(sorted, 0.50)),
            "p75" to round3(percentile(sorted, 0.75)),
            "min" to round3(sorted.first()),
            "max" to round3(sorted.last()),
        )
    }

    private fun percentile(sorted: List<Double>, q: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val pos = q * (sorted.size - 1)
        val lower = pos.toInt()
        val upper = minOf(lower + 1, sorted.lastIndex)
        val frac = pos - lower
        return sorted[lower] * (1.0 - frac) + sorted[upper] * frac
    }

    private fun medianNumber(sorted: List<Int>): Any? {
        if (sorted.isEmpty()) return null
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            val avg = (sorted[mid - 1] + sorted[mid]) / 2.0
            if (avg == avg.toInt().toDouble()) avg.toInt() else round3(avg)
        }
    }

    private fun words(text: String): List<String> =
        WORD_REGEX.findAll(text.lowercase()).map { it.value }.filter { it.isNotBlank() }.toList()

    private fun elapsedMs(startNanos: Long): Long =
        ((System.nanoTime() - startNanos).coerceAtLeast(0L) / 1_000_000L)

    private fun pct(part: Int, total: Int): Double =
        if (total <= 0) 0.0 else round3(part * 100.0 / total)

    private fun round3(value: Double): Double = round(value * 1000.0) / 1000.0

    private fun round6(value: Double): Double = round(value * 1_000_000.0) / 1_000_000.0

    // --- JSON serialization -------------------------------------------------

    fun toJson(
        root: File,
        seedEntities: Long,
        seedRelations: Long,
        afterRuns: List<ProfileRun>,
        noveltyRuns: List<ProfileRun>,
        beforeQueries: List<BenchQuery>,
        beforeByProfile: Map<String, List<BenchQuery>>,
        phase1ByProfile: Map<String, List<BenchQuery>>,
        afterByProfile: Map<String, List<BenchQuery>>,
        matcher: EntityMatcher,
        seedAssetSha256: String,
    ): String {
        val profiles = QueryBenchmarkHarness.profiles()
        val beforeMetricsByProfile = profiles.associate { profile ->
            profile.name to evaluateMetrics(
                profile,
                beforeByProfile.getValue(profile.name),
                matcher,
                REFERENCE_YEAR,
            )
        }
        val phase1MetricsByProfile = profiles.associate { profile ->
            profile.name to evaluateMetrics(
                profile,
                phase1ByProfile.getValue(profile.name),
                matcher,
                REFERENCE_YEAR,
            )
        }
        val afterMetricsByProfile = afterRuns.associate { run ->
            run.profile.name to run.metrics
        }
        val beforeAggregate = aggregateMetrics(profiles, beforeQueries, matcher, REFERENCE_YEAR)
        val phase1Aggregate = aggregateMetrics(
            profiles,
            profiles.flatMap { phase1ByProfile.getValue(it.name) },
            matcher,
            REFERENCE_YEAR,
        )
        val afterAggregate = aggregateMetrics(
            profiles,
            afterRuns.flatMap { it.queries },
            matcher,
            REFERENCE_YEAR,
        )
        val jsonRoot = buildJsonObject {
            put("schema", SCHEMA)
            put("generator", "com.example.feeder.benchmark.QueryComparisonHarness")
            put("queries_per_profile", QUERIES_PER_PROFILE)
            put("reference_year", REFERENCE_YEAR)
            put("fixed_now_ms", FIXED_NOW_MS)
            put("graph_novelty_mix_for_after_profiles", GRAPH_NOVELTY_MIX)
            putJsonObject("seed") {
                put("asset", "app/src/main/assets/entities_seed.bin")
                put("file_sha256", seedAssetSha256)
                put("entities", seedEntities)
                put("relations", seedRelations)
            }
            putJsonObject("metric_definitions") {
                put(
                    "specific_entity_rule",
                    "Identical text rule over all 402,792 entities for Before, Phase 1 and After: " +
                        "entity normalized_name equals the full query, or entity name + curated " +
                        "TopicSuffixPolicy suffix, or a multi-word (>=2) entity name appears as a " +
                        "token-bounded contiguous n-gram, or the query splits into two entity names. " +
                        "Aliases are not used. Primary entity picks exact > entity+suffix > " +
                        "multi-word > pair, then longest phrase, kind priority, popularity, id.",
                )
                put(
                    "specific_entity_query_pct",
                    "% of queries with at least one graph entity match under specific_entity_rule",
                )
                put(
                    "specific_entity_unique_ratio_pct",
                    "distinct primary matched entity ids / total queries",
                )
                put(
                    "obscure_long_tail_pct",
                    "% of all queries whose effective popularity_score is < 0.25 " +
                        "(graph candidate target score for graph queries; resolved graph entity " +
                        "score for menu/fallback and Before/Phase 1 queries; unmatched counts as not obscure)",
                )
                put(
                    "graph_obscure_long_tail_pct",
                    "% of graph-provenance queries with candidate popularity_score < 0.25",
                )
                put(
                    "strict_2_to_4_valid_pct",
                    "queries passing isPlausibleQuery AND isKeywordQuery AND token word count 2..4",
                )
                put(
                    "junk_pct",
                    "queries failing plausible check OR URL/domain OR raw HN/arXiv headline source " +
                        "OR excluded noisy-hub predicate (must be 0%)",
                )
                put(
                    "graph_novelty",
                    "null-year EVERGREEN; release_year > referenceYear+2 is FAR_FUTURE (must be 0%; " +
                        "sampler excludes it). release_year buckets: ARCHIVE <= ref-10, " +
                        "MODERN ref-9..ref-2, FRESH ref-1..ref+1, UPCOMING ref+1..ref+2 with status.",
                )
                put(
                    "domain_distribution",
                    "graph provenance domain when present, else menu category/fallback topic category " +
                        "normalized through GraphDiversityDomains",
                )
                put(
                    "timings",
                    "Host wall-clock observations on sqlite-jdbc; deterministic query output is " +
                        "independent of timings",
                )
            }
            putJsonArray("profiles") {
                for (run in afterRuns) add(profileJson(run, matcher))
            }
            putJsonArray("novelty_sweep") {
                for (run in noveltyRuns) add(sweepJson(run, matcher))
            }
            putJsonObject("comparison") {
                putJsonObject("before") {
                    putProfileMetricsSet(profiles, beforeMetricsByProfile, beforeAggregate)
                }
                putJsonObject("phase1") {
                    putProfileMetricsSet(profiles, phase1MetricsByProfile, phase1Aggregate)
                }
                putJsonObject("after") {
                    putJsonObject("profiles") {
                        for (run in afterRuns) {
                            putJsonObject(run.profile.name) {
                                put("metrics", jsonMap(run.metrics))
                                put("graph", graphSummary(run))
                            }
                        }
                    }
                    put("aggregate", jsonMap(afterAggregate))
                }
            }
            putJsonObject("verdict") {
                val beforeAggSpec = beforeAggregate["specific_entity_query_pct"] as? Double ?: 0.0
                val afterAggSpec = afterAggregate["specific_entity_query_pct"] as? Double ?: 0.0
                val beforeAggObscure = beforeAggregate["obscure_long_tail_pct"] as? Double ?: 0.0
                val afterAggObscure = afterAggregate["obscure_long_tail_pct"] as? Double ?: 0.0
                val beforeAggStrict = beforeAggregate["strict_2_to_4_valid_pct"] as? Double ?: 0.0
                val afterAggStrict = afterAggregate["strict_2_to_4_valid_pct"] as? Double ?: 0.0
                val afterZeroJunk = afterRuns.all {
                    val j = it.metrics["junk_pct"] as? Double ?: 100.0
                    val r = it.metrics["raw_headline_source_pct"] as? Double ?: 100.0
                    val n = it.metrics["noisy_hub_predicate_pct"] as? Double ?: 100.0
                    j == 0.0 && r == 0.0 && n == 0.0
                }
                val sweepByKey = noveltyRuns.associateBy { it.profile.name to it.noveltyMix }
                fun sweepMetric(name: String, nov: Double, key: String): Double {
                    val run = sweepByKey.getValue(name to nov)
                    val novelty = run.metrics["graph_novelty"] as? Map<*, *> ?: emptyMap<Any, Any>()
                    return (novelty[key] as? Number)?.toDouble() ?: 0.0
                }
                val monotonicArchive = listOf(0.0, 0.5, 1.0).let { mixes ->
                    mixes.zipWithNext().all { (a, b) ->
                        sweepMetric("gaming_music_menu", a, "archive_pct") >
                            sweepMetric("gaming_music_menu", b, "archive_pct")
                    }
                }
                val monotonicFresh = listOf(0.0, 0.5, 1.0).let { mixes ->
                    mixes.zipWithNext().all { (a, b) ->
                        sweepMetric("gaming_music_menu", a, "fresh_plus_upcoming_pct") <
                            sweepMetric("gaming_music_menu", b, "fresh_plus_upcoming_pct")
                    }
                }
                val zeroFarFuture = noveltyRuns.all {
                    (it.metrics["graph_far_future_count"] as? Int ?: 0) == 0
                }
                val seededHopPaths = afterRuns.filter { it.profile.menu.isNotEmpty() }.all { run ->
                    val hop1 = run.samplingPathCounts[EntitySamplingPath.HOP1] ?: 0
                    val hop2 = run.samplingPathCounts[EntitySamplingPath.HOP2] ?: 0
                    hop1 > 0 && hop2 > 0
                }
                put("specific_entity_beats_phase0", afterAggSpec > beforeAggSpec)
                put("obscure_long_tail_beats_phase0", afterAggObscure > beforeAggObscure)
                put("naturalness_2_to_4_beats_phase0", afterAggStrict > beforeAggStrict)
                put("zero_junk", afterZeroJunk)
                put("novelty_sweep_monotonic_archive", monotonicArchive)
                put("novelty_sweep_monotonic_fresh_upcoming", monotonicFresh)
                put("novelty_sweep_zero_far_future", zeroFarFuture)
                put("seeded_profiles_emit_hop1_and_hop2", seededHopPaths)
            }
        }
        return Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), jsonRoot)
    }

    private fun JsonObjectBuilder.putProfileMetricsSet(
        profiles: List<QueryBenchmarkHarness.Profile>,
        metricsByProfile: Map<String, Map<String, Any?>>,
        aggregate: Map<String, Any?>,
    ) {
        putJsonObject("profiles") {
            for (profile in profiles) {
                putJsonObject(profile.name) {
                    put("metrics", jsonMap(metricsByProfile.getValue(profile.name)))
                }
            }
        }
        put("aggregate", jsonMap(aggregate))
    }

    private fun profileJson(run: ProfileRun, matcher: EntityMatcher): JsonObject = buildJsonObject {
        put("name", run.profile.name)
        put("description", run.profile.description)
        put("seed", run.profile.seed)
        putJsonObject("parameters") {
            put("comfort", run.profile.comfort)
            put("formatMix", run.profile.formatMix)
            put("popularityMix", run.profile.popularityMix)
            put("noveltyMix", run.noveltyMix)
            put("referenceYear", run.referenceYear)
            put("blacklist", JsonArray(run.profile.blacklist.map(::JsonPrimitive)))
        }
        putJsonObject("random_seeds") {
            put("plan", run.planRandomSeed)
            put("mix", run.mixRandomSeed)
            put("routing", run.routingRandomSeed)
        }
        putJsonArray("menu") {
            for (seed in run.profile.menu) {
                add(buildJsonObject {
                    put("topic", seed.topic)
                    put("weight", seed.weight)
                    put("category", seed.category)
                    put("subcategory", seed.subcategory)
                })
            }
        }
        putJsonObject("mix") {
            put("menuShare", round6(run.mix.menuShare))
            put("fallbackShare", round6(run.mix.fallbackShare))
            put("graphShare", round6(run.mix.graphShare))
        }
        putJsonObject("routing") {
            put("total", run.routing.total)
            put("dropped", run.routing.dropped)
            putJsonObject("perSource") {
                for ((source, count) in run.routing.perSource()) put(source, count)
            }
            putJsonObject("perSourceDomains") {
                for ((source, domains) in run.perSourceDomains) {
                    putJsonObject(source) {
                        for ((domain, count) in domains) put(domain, count)
                    }
                }
            }
            put("routedDomainDistribution", jsonMap(run.routedDomainDistribution))
        }
        put("graph", graphSummary(run))
        put("metrics", jsonMap(run.metrics))
        putJsonArray("queries") {
            for (q in run.queries) add(queryJson(q, matcher, run.referenceYear))
        }
    }

    private fun sweepJson(run: ProfileRun, matcher: EntityMatcher): JsonObject = buildJsonObject {
        put("profile", run.profile.name)
        put(
            "mode",
            if (run.profile.menu.isEmpty()) "empty_menu" else "seeded_menu",
        )
        put("query_count", run.queries.size)
        put("noveltyMix", run.noveltyMix)
        put("popularityMix", run.profile.popularityMix)
        put("referenceYear", run.referenceYear)
        putJsonObject("random_seeds") {
            put("plan", run.planRandomSeed)
            put("mix", run.mixRandomSeed)
            put("routing", run.routingRandomSeed)
        }
        putJsonObject("mix") {
            put("menuShare", round6(run.mix.menuShare))
            put("fallbackShare", round6(run.mix.fallbackShare))
            put("graphShare", round6(run.mix.graphShare))
        }
        put("graph", graphSummary(run))
        put("metrics", jsonMap(run.metrics))
        putJsonObject("routing") {
            put("total", run.routing.total)
            put("dropped", run.routing.dropped)
            putJsonObject("perSource") {
                for ((source, count) in run.routing.perSource()) put(source, count)
            }
            put("routedDomainDistribution", jsonMap(run.routedDomainDistribution))
        }
        putJsonArray("queries") {
            for (q in run.queries) add(queryJson(q, matcher, run.referenceYear))
        }
    }

    private fun SourceQueryRouter.Plan.perSource(): Map<String, Int> =
        SourceWeightPolicy.SOURCES.associateWith { routes[it].orEmpty().size }

    private fun graphSummary(run: ProfileRun): JsonObject = buildJsonObject {
        val stats = run.pool.stats
        val graphQueries = run.queries.count {
            it.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH
        }
        val fallbackQueries = run.queries.count {
            it.provenance.source == QueryMixPolicy.QueryProvenance.FALLBACK
        }
        val menuQueries = run.queries.count { it.reason == QueryMixPolicy.REASON_MENU }
        put("graphCount", graphQueries)
        put("fallbackCount", fallbackQueries)
        put("menuCount", menuQueries)
        put("seedCount", run.pool.seedTopics.size)
        putJsonArray("seedTopics") {
            for (seed in run.pool.seedTopics) {
                add(buildJsonObject {
                    put("topic", seed.topic)
                    put("category", seed.category)
                    put("preferredKinds", JsonArray(seed.preferredKinds.map(::JsonPrimitive)))
                })
            }
        }
        putJsonObject("samplingPath") {
            for (path in listOf(
                EntitySamplingPath.SEED,
                EntitySamplingPath.HOP1,
                EntitySamplingPath.HOP2,
                EntitySamplingPath.BUCKET_FALLBACK,
            )) {
                put(path, run.samplingPathCounts[path] ?: 0)
            }
        }
        putJsonObject("hopDepth") {
            for (depth in 0..2) put(depth.toString(), run.hopDepthCounts[depth] ?: 0)
        }
        putJsonArray("relaxationStepsUsed") {
            for (step in stats?.relaxationStepsUsed.orEmpty()) add(JsonPrimitive(step))
        }
        put("skippedCooldown", stats?.skippedCooldown ?: 0)
        put("skippedDedupe", stats?.skippedDedupe ?: 0)
        put("skippedQuota", stats?.skippedQuota ?: 0)
        put("poolSize", stats?.poolSize ?: run.pool.candidates.size)
        put("targetCount", stats?.targetCount ?: run.queries.size)
        put("graphCandidateCount", run.pool.candidates.size)
        put("fallbackReason", run.pool.fallbackReason)
        put("dbOpenMs", run.pool.dbOpenMs)
        put("indexEnsureMs", run.pool.indexEnsureMs)
        put("planningElapsedMs", run.pool.elapsedMs)
        put("planningWallMs", run.planningWallMs)
        put("mixMs", run.mixMs)
        put("routingMs", run.routingMs)
        put("totalGenerationMs", run.totalGenerationMs)
        put(
            "planningMsPer100Queries",
            if (run.queries.isEmpty()) 0.0 else round3(run.pool.elapsedMs * 100.0 / run.queries.size),
        )
        put(
            "generationMsPer100Queries",
            if (run.queries.isEmpty()) 0.0 else round3(run.totalGenerationMs * 100.0 / run.queries.size),
        )
        put("domainSpreadCount", run.domainCounts.size)
        put("domainDistribution", jsonMap(run.domainCounts))
        put("routedDomainDistribution", jsonMap(run.routedDomainDistribution))
        putJsonObject("perSourceDomains") {
            for ((source, domains) in run.perSourceDomains) {
                putJsonObject(source) {
                    for ((domain, count) in domains) put(domain, count)
                }
            }
        }
    }

    private fun queryJson(
        q: BenchQuery,
        matcher: EntityMatcher,
        referenceYear: Int,
    ): JsonObject = buildJsonObject {
        put("text", q.text)
        put("reason", q.reason)
        put("weight", round6(q.weight))
        put("menuItem", q.menuItem)
        put("routedSources", JsonArray(q.routedSources.map(::JsonPrimitive)))
        putJsonObject("provenance") {
            put("source", q.provenance.source)
            put("hopDepth", q.provenance.hopDepth)
            put("samplingPath", q.provenance.samplingPath)
            put("domain", q.provenance.domain)
            put("kind", q.provenance.kind)
            put("popularityTier", q.provenance.popularityTier)
            put("noveltyTier", q.provenance.noveltyTier)
            put("seedEntityId", q.provenance.seedEntityId)
            put("targetEntityId", q.provenance.targetEntityId)
            put("hubEntityId", q.provenance.hubEntityId)
            put("viaPredicate", q.provenance.viaPredicate)
        }
        val candidate = q.candidate
        if (candidate == null) {
            put("candidate", JsonNull)
        } else {
            putJsonObject("candidate") {
                put("source", candidate.source)
                put("templateId", candidate.templateId)
                put("matchedTopic", candidate.matchedTopic)
                put("popularityScore", round6(candidate.popularityScore))
                if (candidate.releaseYear == null) {
                    put("releaseYear", JsonNull)
                } else {
                    put("releaseYear", candidate.releaseYear)
                }
                put("hubName", candidate.hubName)
            }
        }
        val hits = matcher.hitsFor(q.text)
        putJsonArray("entityMatches") {
            for (hit in hits) {
                add(buildJsonObject {
                    put("entityId", hit.entity.id)
                    put("name", hit.entity.name)
                    put("kind", hit.entity.kind)
                    put("source", hit.entity.source)
                    put("matchType", hit.matchType)
                    put("matchedPhrase", hit.matchedPhrase)
                    put("popularityScore", round6(hit.entity.popularity))
                    if (hit.entity.releaseYear == null) {
                        put("releaseYear", JsonNull)
                    } else {
                        put("releaseYear", hit.entity.releaseYear)
                    }
                    put("noveltyTier", hit.entity.noveltyTier)
                })
            }
        }
        val primary = matcher.primaryFor(q.text)
        if (primary == null) {
            put("primaryEntity", JsonNull)
        } else {
            putJsonObject("primaryEntity") {
                put("entityId", primary.entity.id)
                put("name", primary.entity.name)
                put("kind", primary.entity.kind)
                put("matchType", primary.matchType)
                put("popularityScore", round6(primary.entity.popularity))
                if (primary.entity.releaseYear == null) {
                    put("releaseYear", JsonNull)
                } else {
                    put("releaseYear", primary.entity.releaseYear)
                }
                put("noveltyTier", primary.entity.noveltyTier)
            }
        }
        val graph = q.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH
        val effPop = if (graph && candidate != null) candidate.popularityScore else primary?.entity?.popularity
        val effYear = if (graph && candidate != null) candidate.releaseYear else primary?.entity?.releaseYear
        val effTier = if (graph && candidate != null) {
            candidate.noveltyTier.ifBlank { null }
        } else {
            primary?.entity?.noveltyTier
        }
        if (effPop == null) {
            put("effectivePopularityScore", JsonNull)
        } else {
            put("effectivePopularityScore", round6(effPop))
        }
        if (effYear == null) {
            put("effectiveReleaseYear", JsonNull)
        } else {
            put("effectiveReleaseYear", effYear)
        }
        if (effTier == null) {
            put("effectiveNoveltyTier", JsonNull)
        } else {
            put("effectiveNoveltyTier", effTier)
        }
    }

    private fun jsonMap(map: Map<String, Any?>): JsonObject = buildJsonObject {
        for ((key, value) in map) putJsonValue(key, value)
    }

    private fun JsonObjectBuilder.putJsonValue(key: String, value: Any?) {
        when (value) {
            null -> put(key, JsonNull)
            is Int -> put(key, value)
            is Long -> put(key, value)
            is Double -> put(key, value)
            is Boolean -> put(key, value)
            is String -> put(key, value)
            is Map<*, *> -> putJsonObject(key) {
                for ((k, v) in value) putJsonValue(k.toString(), v)
            }
            is List<*> -> putJsonArray(key) {
                for (item in value) add(JsonPrimitive(item.toString()))
            }
            else -> put(key, value.toString())
        }
    }
}
