package com.example.feeder.graph

import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.TopicSuffixPolicy
import kotlin.random.Random

/** Template ids emitted on [GraphQueryCandidate.templateId]. */
object GraphQueryTemplates {
    const val SEED_BARE = "seed_bare"
    const val SEED_SUFFIX = "seed_suffix"
    const val NEIGHBOR_BARE = "neighbor_bare"
    const val SEED_NEIGHBOR_PAIR = "seed_neighbor_pair"
    const val SIBLING_BARE = "sibling_bare"
    const val SIBLING_SUFFIX = "sibling_suffix"
    const val NEIGHBOR_SUFFIX = "neighbor_suffix"
    const val BUCKET_BARE = "bucket_bare"
    const val BUCKET_SUFFIX = "bucket_suffix"
}

/**
 * A graph-connected discovery query candidate together with its provenance.
 *
 * `hopDepth` 0 targets the matched seed entity, 1 targets an outgoing hub neighbor,
 * and 2 targets a sibling reached through that hub (`entity -> hub <- sibling`).
 */
data class GraphQueryCandidate(
    val query: String,
    val seedEntityId: Long,
    val targetEntityId: Long,
    val matchedTopic: String,
    val hopDepth: Int,
    val viaPredicate: String,
    val kind: String,
    val domain: String,
    val popularityScore: Double,
    val releaseYear: Int?,
    val source: String,
    val templateId: String,
    val popularityTier: String = "",
    val noveltyTier: String = "",
    val samplingPath: String = "",
    /** 0 for seed/bucket-fallback; hub entity id for hop1/hop2 traversal provenance. */
    val hubEntityId: Long = 0L,
    val hubName: String = "",
)

/** A traversed neighbor with hop provenance (1 = outgoing hub, 2 = sibling through hub). */
data class GraphNeighbor(
    val entity: EntityRecord,
    val hopDepth: Int,
    val viaPredicate: String,
    val weight: Double,
    val hubEntityId: Long,
    val hubName: String,
    val hubDegree: Int,
)

/** Pure text/source/predicate guards used by the graph query builder. */
object EntityQueryGuards {
    /** Predicates allowed to drive graph expansion. */
    val HIGH_SIGNAL_PREDICATES: List<String> = listOf(
        "genre",
        "developer",
        "publisher",
        "studio",
        "director",
        "author",
        "artist",
        "label",
        "series",
        "league",
        "team",
        "field",
        "network",
        "subject",
    )

    /** Noisy hub predicates: never used as default query hops (metadata only). */
    val EXCLUDED_HUB_PREDICATES: Set<String> = setOf(
        "source_host",
        "country",
        "from_area",
        "begin_area",
        "platform",
        "nationality",
        "division",
    )

    /** Raw feed/headline sources are never primary query topics. */
    val RAW_HEADLINE_SOURCES: Set<String> = setOf("hn_algolia", "hn_firebase", "arxiv")

    const val MAX_ENTITY_NAME_WORDS: Int = 5

    private val MULTI_SPACE = Regex("\\s+")
    private val BRACKETED = Regex("[\\[(]([^\\])]*)[\\])]")
    private val EDITION_KEYWORDS = Regex(
        "(?i)\\b(remaster(?:ed)?|deluxe|ultimate|complete|special|expanded|anniversary|" +
            "collector'?s?|limited|bonus|original\\s+soundtrack|soundtrack|motion\\s+picture|" +
            "ost|ep|single|live|acoustic|mono|stereo|explicit|clean|reissue|edition|version|" +
            "chart|billboard|disambiguation|lp|album)\\b",
    )
    private val YEAR_IN_BRACKETS = Regex("^(19|20)\\d{2}$")
    private const val EDITION_BODY =
        "remaster(?:ed)?(?:\\s+\\d{4})?|deluxe(?:\\s+(?:edition|version))?|" +
            "ultimate(?:\\s+edition)?|complete(?:\\s+edition)?|" +
            "special(?:\\s+edition)?|expanded(?:\\s+edition)?|" +
            "anniversary(?:\\s+edition)?|collector'?s?\\s+edition|" +
            "limited(?:\\s+edition)?|bonus(?:\\s+(?:track|version))?|" +
            "original\\s+soundtrack|soundtrack|motion\\s+picture|ost|ep|" +
            "reissue|edition|explicit|clean(?:\\s+version)?|mono|stereo"
    private val TRAILING_DASH_JUNK = Regex(
        "(?i)\\s*[-–—]\\s*(?:$EDITION_BODY|single|lp|live|acoustic)$",
    )
    private val TRAILING_WORD_JUNK = Regex(
        "(?i)\\s+(?:$EDITION_BODY)$",
    )
    private val URL_SCHEME = Regex("(?i)(https?://|www\\.)")
    private val HOSTNAME_LIKE = Regex("(?i)^[a-z0-9][a-z0-9-]*(\\.[a-z0-9][a-z0-9-]*)+$")
    private val DOMAIN_IN_TEXT = Regex(
        "(?i)\\b[a-z0-9][a-z0-9-]*\\.(?:com|org|net|io|dev|app|ai|co|tv|me|gg|" +
            "info|edu|gov|uk|de|fr|jp|ru|pl|online|site|xyz|ly|be|us|ca)\\b",
    )
    private val PUNCTUATION_RUN = Regex("[!?*#@~^_=+`$%]{2,}|\\.{2,}")
    private val BARE_YEAR = Regex("^(?:19|20)\\d{2}$")
    private val RAW_ID = Regex("(?i)^(?:[a-z]{1,4}\\d{4,}|q\\d{2,}|[a-z]+[-_]\\d{5,})$")
    private val WORD_SPLIT = Regex("[^\\p{L}\\p{N}']+")

    fun stripEditionJunk(raw: String): String {
        var text = raw.replace(MULTI_SPACE, " ").trim()
        if (text.isEmpty()) return ""
        // Remove benign edition/soundtrack/disambiguation parentheticals in a loop.
        var bracketChanged = true
        while (bracketChanged) {
            bracketChanged = false
            val next = BRACKETED.replace(text) { match ->
                val inner = match.groupValues[1].trim()
                if (EDITION_KEYWORDS.containsMatchIn(inner) || YEAR_IN_BRACKETS.matches(inner)) {
                    bracketChanged = true
                    " "
                } else {
                    match.value
                }
            }
            text = next.replace(MULTI_SPACE, " ").trim()
            if (text.isEmpty()) return raw.replace(MULTI_SPACE, " ").trim()
        }
        // Remove trailing "- EP", "Deluxe Edition", "(Remastered)"-style junk.
        // Dash forms may carry single/live/acoustic markers; bare word forms stay
        // conservative so real short titles ("The Album", "Live") are not mangled.
        var changed = true
        while (changed) {
            changed = false
            val next = TRAILING_DASH_JUNK.replace(text, "")
                .let { TRAILING_WORD_JUNK.replace(it, "") }
                .replace(MULTI_SPACE, " ")
                .trim()
            if (next.isNotEmpty() && next != text) {
                text = next
                changed = true
            }
        }
        val stripped = text.trimEnd('-', '–', '—', ':', ',').trim()
        return stripped.ifEmpty { raw.replace(MULTI_SPACE, " ").trim() }
    }

    /** Lowercase, punctuation-free phrase used for query composition. */
    fun toQueryPhrase(raw: String): String =
        EntityTextPolicy.normalizeName(stripEditionJunk(raw))

    fun isRawHeadlineSource(source: String): Boolean =
        source.trim().lowercase() in RAW_HEADLINE_SOURCES

    fun isUrlOrDomain(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        if (URL_SCHEME.containsMatchIn(text)) return true
        if (HOSTNAME_LIKE.matches(text)) return true
        return DOMAIN_IN_TEXT.containsMatchIn(text)
    }

    fun hasPunctuationSpam(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return true
        if (text.any { it == '\n' || it == '\r' || it == '\t' }) return true
        if (PUNCTUATION_RUN.containsMatchIn(text)) return true
        val lettersOrDigits = text.count { it.isLetterOrDigit() }
        if (lettersOrDigits == 0) return true
        val symbols = text.count { !it.isLetterOrDigit() && !it.isWhitespace() }
        return symbols >= 4 && symbols * 2 >= text.length
    }

    fun looksLikeBareYearOrCode(raw: String): Boolean {
        val phrase = EntityTextPolicy.normalizeName(stripEditionJunk(raw))
        if (phrase.isEmpty()) return true
        if (BARE_YEAR.matches(phrase)) return true
        if (phrase.all { it.isDigit() }) return true
        val compact = raw.trim()
        if (RAW_ID.matches(compact)) return true
        if (compact.none { it.isWhitespace() } &&
            compact.any { it.isDigit() } &&
            compact.count { it.isDigit() } >= 4 &&
            compact.length <= 12
        ) {
            return true
        }
        return false
    }

    fun wordCount(text: String): Int =
        text.trim().split(WORD_SPLIT).count { it.isNotBlank() }

    /**
     * True when [entity] is clean enough to be a primary query topic (seed or target).
     * Rejects raw HN/arXiv entities, URLs/domains, years/raw ids, punctuation spam,
     * overly long titles and implausible/gibberish strings.
     */
    fun isQueryableEntity(
        entity: EntityRecord,
        disallowedNormalizedNames: Set<String> = emptySet(),
    ): Boolean {
        if (isRawHeadlineSource(entity.source)) return false
        val rawName = entity.name.trim()
        if (rawName.isEmpty()) return false
        if (isUrlOrDomain(rawName)) return false
        if (hasPunctuationSpam(rawName)) return false
        if (looksLikeBareYearOrCode(rawName)) return false
        val stripped = stripEditionJunk(rawName)
        if (isUrlOrDomain(stripped)) return false
        val phrase = toQueryPhrase(rawName)
        if (phrase.isEmpty()) return false
        val words = wordCount(phrase)
        if (words <= 0 || words > MAX_ENTITY_NAME_WORDS) return false
        if (!QueryMixPolicy.isPlausibleQuery(phrase)) return false
        if (phrase in disallowedNormalizedNames) return false
        if (entity.normalizedName in disallowedNormalizedNames) return false
        return true
    }
}

/** Kind/category -> domain/suffix category mapping shared by query generation. */
object EntityDomainPolicy {
    fun domainFor(entity: EntityRecord): String {
        val cats = entity.categories.map { it.lowercase() }
        fun hasAny(vararg keys: String): Boolean =
            keys.any { key -> cats.any { it.contains(key) } }

        return when (entity.kind) {
            EntityKinds.GAME -> "Gaming"
            EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM -> "Music"
            EntityKinds.TV_SHOW, EntityKinds.FILM, EntityKinds.ANIME -> "Film & TV"
            EntityKinds.BOOK -> "Books & Words"
            EntityKinds.ATHLETE, EntityKinds.TEAM -> "Sports & Movement"
            EntityKinds.SCIENCE -> "Science"
            EntityKinds.TECH -> "Tech"
            EntityKinds.HISTORY -> "History"
            EntityKinds.PLACE -> "Travel & Places"
            EntityKinds.CREATOR -> when {
                hasAny("music") -> "Music"
                hasAny("game") -> "Gaming"
                hasAny("anime", "tv", "film") -> "Film & TV"
                hasAny("book") -> "Books & Words"
                hasAny("sport") -> "Sports & Movement"
                hasAny("science") -> "Science"
                hasAny("tech", "programming") -> "Tech"
                hasAny("history") -> "History"
                else -> "Creators"
            }
            EntityKinds.TOPIC -> when {
                hasAny("music") -> "Music"
                hasAny("game") -> "Gaming"
                hasAny("anime", "tv", "film") -> "Film & TV"
                hasAny("book") -> "Books & Words"
                hasAny("sport") -> "Sports & Movement"
                hasAny("science") -> "Science"
                hasAny("tech", "programming") -> "Tech"
                hasAny("history") -> "History"
                hasAny("place") -> "Travel & Places"
                else -> "Topics"
            }
            else -> "General"
        }
    }

    fun preferredKindsFor(category: String): List<String> {
        val raw = category.trim().lowercase().replace(Regex("\\s+"), " ")
        if (raw.isEmpty()) return emptyList()
        val canonical = TopicSuffixPolicy.normalizeCategory(raw) ?: raw
        return when (canonical.lowercase()) {
            "gaming", "games", "game", "video games", "esports" -> listOf(EntityKinds.GAME)
            "music" -> listOf(EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM)
            "film & tv", "movies & tv", "tv & film", "film", "tv", "movies", "cinema" ->
                listOf(EntityKinds.TV_SHOW, EntityKinds.FILM, EntityKinds.ANIME)
            "books & words", "books", "literature", "writing", "anime" ->
                if (canonical.lowercase() == "anime") {
                    listOf(EntityKinds.ANIME, EntityKinds.TV_SHOW, EntityKinds.FILM)
                } else {
                    listOf(EntityKinds.BOOK)
                }
            "sports & movement", "sports", "sport", "movement", "outdoors", "outdoor" ->
                listOf(EntityKinds.TEAM, EntityKinds.ATHLETE)
            "science", "everyday physics", "astronomy", "food science" ->
                listOf(EntityKinds.SCIENCE, EntityKinds.TECH)
            "tech", "engineering", "electronics", "programming", "computers", "technology",
            "tech & gadgets", "gadgets", "machines & workshop" ->
                listOf(EntityKinds.TECH, EntityKinds.CREATOR)
            "history", "geography", "archaeology" ->
                listOf(EntityKinds.HISTORY, EntityKinds.PLACE, EntityKinds.TOPIC)
            "travel & places", "travel", "places" ->
                listOf(EntityKinds.PLACE, EntityKinds.TOPIC)
            "creators", "creators / people", "people" -> listOf(EntityKinds.CREATOR)
            "topics" -> listOf(EntityKinds.TOPIC)
            else -> emptyList()
        }
    }
}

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
        val matchedTopic = topic.replace(Regex("\\s+"), " ").trim()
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
            val query = rawQuery.replace(Regex("\\s+"), " ").trim().lowercase()
            if (query.isEmpty()) return false
            val words = EntityQueryGuards.wordCount(query)
            if (words !in 2..4) return false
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
        const val MAX_SUFFIX_VARIANTS_PER_TARGET: Int = 2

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
