package com.example.feeder.graph

import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.TopicSuffixPolicy
import kotlin.random.Random

/**
 * Builds deterministic, graph-connected 2-4 word discovery queries over [EntityGraphCore].
 *
 * - [findSeedEntities] combines FTS5 prefix/BM25 candidates with an exact
 *   `normalized_name` index lookup and reranks exact names above prefix/token
 *   matches, with preferred-kind/popularity/BM25 tie-breakers.
 * - [expandNeighbors] traverses high-signal relations only, skips noisy hub
 *   predicates, excludes self-loops/duplicate titles and caps/demotes mega-hubs.
 * - [buildQueries] composes 2-4 word queries validated by `QueryMixPolicy`
 *   (`isPlausibleQuery` + `isKeywordQuery`) and `TopicSuffixPolicy` suffixes,
 *   with an injectable [Random] for deterministic output.
 */
class EntityGraphQueryBuilder(
    private val core: EntityGraphCore,
    private val random: Random = Random(0),
    private val maxHubs: Int = DEFAULT_MAX_HUBS,
    private val siblingsPerHub: Int = DEFAULT_SIBLINGS_PER_HUB,
    private val megaHubDegreeThreshold: Int = DEFAULT_MEGA_HUB_DEGREE_THRESHOLD,
    private val referenceYear: Int = java.time.LocalDate.now().year,
) {

    private val excludedPredicates: Set<String> get() = EntityQueryGuards.EXCLUDED_HUB_PREDICATES

    /**
     * FTS5 prefix + exact normalized-name lookup with deterministic exact-first reranking.
     */
    fun findSeedEntities(
        query: String,
        limit: Int = 10,
        preferredKinds: Collection<String> = emptyList(),
    ): List<EntityRecord> {
        val cap = limit.coerceIn(1, 100)
        val cleanedQuery = EntityQueryGuards.stripEditionJunk(query)
        val normalizedQuery = EntityTextPolicy.normalizeName(cleanedQuery)
        if (normalizedQuery.isEmpty()) return emptyList()
        val cleanQuery = if (cleanedQuery.isNotBlank()) cleanedQuery else query
        val preferred = preferredKinds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        val exact = core.entitiesByNormalizedName(normalizedQuery, limit = EXACT_LOOKUP_LIMIT)
        val candidates = LinkedHashMap<Long, EntityRecord>()
        val ftsById = LinkedHashMap<Long, Double>()
        fun ingest(matches: List<EntityMatch>) {
            for (match in matches) {
                candidates.putIfAbsent(match.entity.id, match.entity)
                val previous = ftsById[match.entity.id]
                if (previous == null || match.bm25 < previous) {
                    ftsById[match.entity.id] = match.bm25
                }
            }
        }
        for (entity in exact) candidates[entity.id] = entity
        val ftsLimit = maxOf(cap * 4, DEFAULT_FTS_CANDIDATES)
        ingest(core.searchEntities(cleanQuery, limit = ftsLimit))
        if (preferred.isNotEmpty()) {
            ingest(
                core.searchEntities(
                    query = cleanQuery,
                    limit = maxOf(cap * 2, 20),
                    kinds = preferred,
                ),
            )
        }

        val scored = candidates.values
            .filter { EntityQueryGuards.isQueryableEntity(it) }
            .map { entity ->
                SeedScore(
                    entity = entity,
                    score = seedScore(
                        entity = entity,
                        normalizedQuery = normalizedQuery,
                        preferredKinds = preferred,
                        bm25 = ftsById[entity.id] ?: 0.0,
                    ),
                )
            }
            .sortedWith(
                compareByDescending<SeedScore> { it.score }
                    .thenByDescending { it.entity.popularity }
                    .thenBy { it.entity.name.lowercase() }
                    .thenBy { it.entity.kind }
                    .thenBy { it.entity.id },
            )
        return scored.take(cap).map { it.entity }
    }

    private data class SeedScore(val entity: EntityRecord, val score: Double)

    private fun seedScore(
        entity: EntityRecord,
        normalizedQuery: String,
        preferredKinds: Set<String>,
        bm25: Double,
    ): Double {
        val cleanName = EntityTextPolicy.normalizeName(EntityQueryGuards.stripEditionJunk(entity.name))
        val exactName = cleanName == normalizedQuery || entity.normalizedName == normalizedQuery
        val exactAlias = !exactName && entity.aliases.any { alias ->
            EntityTextPolicy.normalizeName(EntityQueryGuards.stripEditionJunk(alias)) == normalizedQuery
        }
        val queryTokens = normalizedQuery.split(' ').filter { it.isNotEmpty() }
        val nameTokens = cleanName.split(' ').filter { it.isNotEmpty() }
        val matchedTokens = queryTokens.count { q ->
            nameTokens.any { n -> n == q || n.startsWith(q) }
        }
        val coverage = if (queryTokens.isEmpty()) 0.0 else matchedTokens.toDouble() / queryTokens.size
        val precision = if (nameTokens.isEmpty()) 0.0 else matchedTokens.toDouble() / nameTokens.size
        val tokenScore = 0.7 * coverage + 0.3 * precision
        val prefixMatch = cleanName.startsWith("$normalizedQuery ") ||
            (queryTokens.size == 1 && nameTokens.firstOrNull()?.startsWith(normalizedQuery) == true)
        val kindWeight = KIND_WEIGHTS[entity.kind] ?: 0.5
        val preferredBonus = if (entity.kind in preferredKinds) 1.0 else 0.0
        val bm25Score = (-bm25).coerceIn(0.0, 50.0)
        return (if (exactName) 1_000.0 else 0.0) +
            (if (exactAlias) 600.0 else 0.0) +
            tokenScore * 120.0 +
            (if (prefixMatch) 30.0 else 0.0) +
            kindWeight * 20.0 +
            preferredBonus * 25.0 +
            entity.popularity.coerceIn(0.0, 1.0) * 12.0 +
            bm25Score * 0.2
    }

    /**
     * Traverses outgoing high-signal edges (hop 1) and reverse siblings through each
     * bounded hub (hop 2, same kind as the seed for topical coherence).
     */
    fun expandNeighbors(
        seed: EntityRecord,
        predicates: Collection<String> = EntityQueryGuards.HIGH_SIGNAL_PREDICATES,
        maxHubs: Int = this.maxHubs,
        siblingsPerHub: Int = this.siblingsPerHub,
        megaHubDegreeThreshold: Int = this.megaHubDegreeThreshold,
        sameKindSiblingsOnly: Boolean = true,
    ): List<GraphNeighbor> {
        val allowed = predicates
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it !in excludedPredicates }
            .distinct()
        if (allowed.isEmpty()) return emptyList()
        val seedNormalized = EntityTextPolicy.normalizeName(EntityQueryGuards.stripEditionJunk(seed.name))
        val hubCap = maxHubs.coerceIn(0, 32)
        val siblingCap = siblingsPerHub.coerceIn(1, 100)
        if (hubCap == 0) return emptyList()

        val outgoing = core.outgoingNeighbors(seed.id, limit = OUTGOING_FETCH_LIMIT, predicates = allowed)
        val hubs = ArrayList<HubCandidate>()
        val seenHubs = HashSet<Pair<Long, String>>()
        for (edge in outgoing) {
            val hub = edge.entity
            if (hub.id == seed.id) continue
            if (!EntityQueryGuards.isQueryableEntity(hub)) continue
            val key = hub.id to edge.predicate
            if (!seenHubs.add(key)) continue
            val degree = core.incomingRelationCount(hub.id, listOf(edge.predicate))
            hubs += HubCandidate(
                entity = hub,
                predicate = edge.predicate,
                weight = edge.weight,
                degree = degree,
            )
        }
        if (hubs.isEmpty()) return emptyList()

        // Deterministic order: strongest edge, then hubs that actually have siblings, then popularity/name/id.
        val orderedHubs = hubs.sortedWith(
            compareByDescending<HubCandidate> { it.degree > 1 }
                .thenByDescending { it.weight }
                .thenByDescending { it.entity.popularity }
                .thenBy { it.entity.name.lowercase() }
                .thenBy { it.entity.id },
        )
        val narrow = orderedHubs.filter { it.degree <= megaHubDegreeThreshold }
        val broad = orderedHubs.filter { it.degree > megaHubDegreeThreshold }
        val selectedHubs = if (narrow.isNotEmpty()) {
            // Skip overly broad hubs when narrower hubs exist; cap reported hubs.
            narrow.take(hubCap)
        } else {
            // Only broad hubs available: allow a single bounded expansion so results never starve.
            broad.take(minOf(hubCap, 1))
        }
        if (selectedHubs.isEmpty()) return emptyList()

        val results = ArrayList<GraphNeighbor>()
        val seenSiblingNames = HashSet<String>()
        seenSiblingNames += seedNormalized
        seenSiblingNames += seed.normalizedName
        val seenSiblingIds = HashSet<Long>()
        seenSiblingIds += seed.id

        for (hub in selectedHubs) {
            results += GraphNeighbor(
                entity = hub.entity,
                hopDepth = 1,
                viaPredicate = hub.predicate,
                weight = hub.weight,
                hubEntityId = hub.entity.id,
                hubName = hub.entity.name,
                hubDegree = hub.degree,
            )
        }

        for (hub in selectedHubs) {
            val fetchLimit = minOf(siblingCap * 3 + 4, MAX_SIBLING_FETCH)
            val siblings = core.siblingsByObject(
                hubId = hub.entity.id,
                excludeEntityId = seed.id,
                kinds = if (sameKindSiblingsOnly) listOf(seed.kind) else emptyList(),
                predicates = listOf(hub.predicate),
                limit = fetchLimit,
            )
            if (hub.entity.name.isNotBlank()) seenSiblingNames += hub.entity.normalizedName
            var addedForHub = 0
            for (sibling in siblings) {
                if (addedForHub >= siblingCap) break
                val target = sibling.entity
                if (target.id == seed.id || target.id == hub.entity.id) continue
                if (!seenSiblingIds.add(target.id)) continue
                if (!EntityQueryGuards.isQueryableEntity(target, disallowedNormalizedNames = seenSiblingNames)) {
                    continue
                }
                val phrase = EntityQueryGuards.toQueryPhrase(target.name)
                if (phrase in seenSiblingNames) continue
                seenSiblingNames += phrase
                seenSiblingNames += target.normalizedName
                results += GraphNeighbor(
                    entity = target,
                    hopDepth = 2,
                    viaPredicate = hub.predicate,
                    weight = sibling.weight,
                    hubEntityId = hub.entity.id,
                    hubName = hub.entity.name,
                    hubDegree = hub.degree,
                )
                addedForHub++
            }
        }
        return results
    }

    private data class HubCandidate(
        val entity: EntityRecord,
        val predicate: String,
        val weight: Double,
        val degree: Int,
    )

    /** Builds validated query candidates for one menu/topic seed. */
    fun buildQueries(
        topic: String,
        category: String = "",
        maxQueries: Int = DEFAULT_QUERIES_PER_TOPIC,
        preferredKinds: Collection<String> = EntityDomainPolicy.preferredKindsFor(category),
        random: Random = this.random,
        candidateFilter: (GraphQueryCandidate) -> Boolean = { true },
    ): List<GraphQueryCandidate> {
        val cap = maxQueries.coerceIn(1, 200)
        val matchedTopic = EntityTextPolicy.collapseWhitespace(topic).trim()
        if (matchedTopic.isEmpty()) return emptyList()
        val seed = findSeedEntities(
            query = matchedTopic,
            limit = 5,
            preferredKinds = preferredKinds,
        ).firstOrNull() ?: return emptyList()
        val candidates = candidatesForSeed(
            seed = seed,
            matchedTopic = matchedTopic,
            random = random,
            candidateFilter = candidateFilter,
        )
        return candidates.take(cap)
    }

    /** Builds a deterministic, category-interleaved mix across several menu topics. */
    fun buildQueries(
        topics: List<QueryTopicSeed>,
        maxQueries: Int = DEFAULT_MIX_QUERIES,
        random: Random = this.random,
        candidateFilter: (GraphQueryCandidate) -> Boolean = { true },
    ): List<GraphQueryCandidate> {
        if (topics.isEmpty()) return emptyList()
        val cap = maxQueries.coerceIn(1, 500)
        val perTopic = minOf(DEFAULT_QUERIES_PER_TOPIC, cap)
        val lists = topics.map { seed ->
            buildQueries(
                topic = seed.topic,
                category = seed.category,
                maxQueries = perTopic,
                random = random,
                candidateFilter = candidateFilter,
            )
        }
        val out = ArrayList<GraphQueryCandidate>()
        val seenQueries = HashSet<String>()
        val pointers = IntArray(lists.size)
        while (out.size < cap) {
            var progressed = false
            for (index in lists.indices) {
                while (pointers[index] < lists[index].size) {
                    val candidate = lists[index][pointers[index]++]
                    if (seenQueries.add(candidate.query.lowercase())) {
                        out += candidate
                        progressed = true
                        break
                    }
                }
                if (out.size >= cap) break
            }
            if (!progressed) break
        }
        return out
    }

    private fun candidatesForSeed(
        seed: EntityRecord,
        matchedTopic: String,
        random: Random,
        candidateFilter: (GraphQueryCandidate) -> Boolean,
    ): List<GraphQueryCandidate> {
        if (!EntityQueryGuards.isQueryableEntity(seed)) return emptyList()
        val seedPhrase = EntityQueryGuards.toQueryPhrase(seed.name)
        val seedWords = EntityQueryGuards.wordCount(seedPhrase)
        if (seedWords == 0) return emptyList()

        val depth0 = ArrayList<GraphQueryCandidate>()
        val depth1 = ArrayList<GraphQueryCandidate>()
        val depth2 = ArrayList<GraphQueryCandidate>()
        val seen = HashSet<String>()
        val seedDisallowed = setOf(seedPhrase, seed.normalizedName)

        fun add(
            bucket: MutableList<GraphQueryCandidate>,
            rawQuery: String,
            target: EntityRecord,
            hopDepth: Int,
            viaPredicate: String,
            templateId: String,
            disallowedNames: Set<String> = seedDisallowed,
            hubEntityId: Long = 0L,
            hubName: String = "",
        ): Boolean {
            if (!EntityQueryGuards.isQueryableEntity(target, disallowedNormalizedNames = disallowedNames)) {
                return false
            }
            val query = EntityTextPolicy.collapseWhitespace(rawQuery).trim().lowercase()
            if (query.isEmpty()) return false
            val words = EntityQueryGuards.wordCount(query)
            if (words !in 2..4) return false
            if (query.split(' ').count { it.isNotBlank() } !in 2..4) return false
            val tokens = query.split(' ').filter { it.isNotBlank() }
            if (tokens.size != tokens.toSet().size) return false
            if (!QueryMixPolicy.isPlausibleQuery(query)) return false
            if (!QueryMixPolicy.isKeywordQuery(query)) return false
            val key = query.lowercase()
            if (key in seen) return false
            val candidate = GraphQueryCandidate(
                query = query,
                seedEntityId = seed.id,
                targetEntityId = target.id,
                matchedTopic = matchedTopic,
                hopDepth = hopDepth,
                viaPredicate = viaPredicate,
                kind = target.kind,
                domain = EntityDomainPolicy.domainFor(target),
                popularityScore = target.popularity.coerceIn(0.0, 1.0),
                releaseYear = target.releaseYear,
                source = target.source,
                templateId = templateId,
                popularityTier = PopularityTierPolicy.classify(target.popularity),
                noveltyTier = NoveltyTierPolicy.classify(target, referenceYear).id,
                samplingPath = when (hopDepth) {
                    0 -> EntitySamplingPath.SEED
                    1 -> EntitySamplingPath.HOP1
                    else -> EntitySamplingPath.HOP2
                },
                hubEntityId = hubEntityId,
                hubName = hubName,
            )
            if (!candidateFilter(candidate)) return false
            seen += key
            bucket += candidate
            return true
        }

        fun addSuffixQueries(
            bucket: MutableList<GraphQueryCandidate>,
            target: EntityRecord,
            targetPhrase: String,
            hopDepth: Int,
            viaPredicate: String,
            templateId: String,
            maxVariants: Int = MAX_SUFFIX_VARIANTS_PER_TARGET,
            disallowedNames: Set<String> = seedDisallowed,
            hubEntityId: Long = 0L,
            hubName: String = "",
        ) {
            val entityWords = EntityQueryGuards.wordCount(targetPhrase)
            if (entityWords <= 0 || entityWords >= 4) return
            val domain = EntityDomainPolicy.domainFor(target)
            val entityTokens = targetPhrase.split(' ').filter { it.isNotBlank() }.toSet()
            val suffixes = TopicSuffixPolicy.suffixesFor(domain, targetPhrase)
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .filter { suffix ->
                    val suffixWords = EntityQueryGuards.wordCount(suffix)
                    if (entityWords + suffixWords !in 2..4) return@filter false
                    val suffixTokens = suffix.split(' ').filter { it.isNotBlank() }
                    if (suffixTokens.all { it in entityTokens }) return@filter false
                    TopicSuffixPolicy.isSuffixAllowed(domain, targetPhrase, suffix)
                }
                .distinct()
                .shuffled(random)
            var added = 0
            for (suffix in suffixes) {
                if (added >= maxVariants) break
                if (add(
                        bucket = bucket,
                        rawQuery = "$targetPhrase $suffix",
                        target = target,
                        hopDepth = hopDepth,
                        viaPredicate = viaPredicate,
                        templateId = templateId,
                        disallowedNames = disallowedNames,
                        hubEntityId = hubEntityId,
                        hubName = hubName,
                    )
                ) {
                    added++
                }
            }
        }

        // Depth 0: matched seed.
        if (seedWords in 2..4) {
            add(
                depth0,
                seedPhrase,
                seed,
                0,
                "",
                GraphQueryTemplates.SEED_BARE,
                disallowedNames = emptySet(),
            )
        }
        addSuffixQueries(
            depth0,
            seed,
            seedPhrase,
            0,
            "",
            GraphQueryTemplates.SEED_SUFFIX,
            disallowedNames = emptySet(),
        )

        // Depth 1 & 2: graph neighbors.
        val neighbors = expandNeighbors(seed)
        for (neighbor in neighbors) {
            val target = neighbor.entity
            val targetPhrase = EntityQueryGuards.toQueryPhrase(target.name)
            val targetWords = EntityQueryGuards.wordCount(targetPhrase)
            if (targetWords == 0) continue
            if (neighbor.hopDepth == 1) {
                if (targetWords in 2..4) {
                    add(
                        depth1,
                        targetPhrase,
                        target,
                        1,
                        neighbor.viaPredicate,
                        GraphQueryTemplates.NEIGHBOR_BARE,
                        disallowedNames = seedDisallowed,
                        hubEntityId = neighbor.hubEntityId,
                        hubName = neighbor.hubName,
                    )
                }
                val pair = "$seedPhrase $targetPhrase"
                if (EntityQueryGuards.wordCount(pair) in 2..4 &&
                    targetPhrase != seedPhrase &&
                    !targetPhrase.split(' ').all { it in seedPhrase.split(' ') }
                ) {
                    add(
                        depth1,
                        pair,
                        target,
                        1,
                        neighbor.viaPredicate,
                        GraphQueryTemplates.SEED_NEIGHBOR_PAIR,
                        disallowedNames = seedDisallowed,
                        hubEntityId = neighbor.hubEntityId,
                        hubName = neighbor.hubName,
                    )
                }
            } else if (neighbor.hopDepth == 2) {
                if (targetWords in 2..4) {
                    add(
                        depth2,
                        targetPhrase,
                        target,
                        2,
                        neighbor.viaPredicate,
                        GraphQueryTemplates.SIBLING_BARE,
                        disallowedNames = seedDisallowed,
                        hubEntityId = neighbor.hubEntityId,
                        hubName = neighbor.hubName,
                    )
                }
                addSuffixQueries(
                    depth2,
                    target,
                    targetPhrase,
                    2,
                    neighbor.viaPredicate,
                    GraphQueryTemplates.SIBLING_SUFFIX,
                    hubEntityId = neighbor.hubEntityId,
                    hubName = neighbor.hubName,
                )
            }
        }

        // Deterministic round-robin so seed, hub and sibling depths are all represented.
        val buckets = listOf(depth0, depth1, depth2)
        val maxSize = buckets.maxOfOrNull { it.size } ?: 0
        val out = ArrayList<GraphQueryCandidate>()
        for (index in 0 until maxSize) {
            for (bucket in buckets) {
                bucket.getOrNull(index)?.let { out += it }
            }
        }
        return out
    }

    data class QueryTopicSeed(
        val topic: String,
        val category: String = "",
        /** Optional menu-derived kind hints; empty falls back to category mapping. */
        val preferredKinds: List<String> = emptyList(),
    )

    companion object {
        const val DEFAULT_MAX_HUBS: Int = 8
        const val DEFAULT_SIBLINGS_PER_HUB: Int = 12
        const val DEFAULT_MEGA_HUB_DEGREE_THRESHOLD: Int = 1_000
        const val DEFAULT_QUERIES_PER_TOPIC: Int = 12
        const val DEFAULT_MIX_QUERIES: Int = 50
        const val MAX_SUFFIX_VARIANTS_PER_TARGET: Int = 1

        private const val EXACT_LOOKUP_LIMIT: Int = 32
        private const val DEFAULT_FTS_CANDIDATES: Int = 40
        private const val OUTGOING_FETCH_LIMIT: Int = 64
        private const val MAX_SIBLING_FETCH: Int = 200

        private val KIND_WEIGHTS: Map<String, Double> = mapOf(
            EntityKinds.GAME to 1.0,
            EntityKinds.MUSIC_ARTIST to 1.0,
            EntityKinds.TV_SHOW to 1.0,
            EntityKinds.FILM to 1.0,
            EntityKinds.ANIME to 1.0,
            EntityKinds.BOOK to 1.0,
            EntityKinds.ATHLETE to 0.95,
            EntityKinds.TEAM to 0.95,
            EntityKinds.ALBUM to 0.85,
            EntityKinds.TECH to 0.80,
            EntityKinds.SCIENCE to 0.80,
            EntityKinds.HISTORY to 0.80,
            EntityKinds.PLACE to 0.70,
            EntityKinds.CREATOR to 0.60,
            EntityKinds.TOPIC to 0.55,
            EntityKinds.OTHER to 0.40,
        )
    }
}
